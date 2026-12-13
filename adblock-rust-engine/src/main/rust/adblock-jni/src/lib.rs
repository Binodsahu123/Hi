use std::collections::{HashMap, HashSet};
use std::panic::{self, AssertUnwindSafe};
use std::sync::RwLock;

use adblock::Engine;
use adblock::lists::{FilterFormat, FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::{PermissionMask, Resource};
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jbyteArray, jlong, jobjectArray, jstring};

const TRUSTED_PERMISSION_MASK: u8 = 0xFF;

struct AdBlockEngineHandle {
    engine: RwLock<Engine>,
    popup_engine: RwLock<Option<Engine>>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum IfState {
    Normal,
    IfTrue,
    IfFalse,
    IfUnknown,
}

fn preprocess_filter_list(raw: &str) -> String {
    let mut vars: HashMap<&str, bool> = HashMap::new();
    vars.insert("ext_ublock", true);
    vars.insert("ext_ubol", false);
    vars.insert("ext_devbuild", false);
    vars.insert("env_devbuild", false);
    vars.insert("env_chromium", true);
    vars.insert("env_edge", false);
    vars.insert("env_firefox", false);
    vars.insert("env_legacy", false);
    vars.insert("env_mobile", true);
    vars.insert("env_mv3", false);
    vars.insert("env_safari", false);
    vars.insert("cap_html_filtering", false);
    vars.insert("cap_ipaddress", false);
    vars.insert("cap_user_stylesheet", true);
    vars.insert("false", false);
    vars.insert("ext_abp", false);
    vars.insert("adguard", false);
    vars.insert("adguard_app_android", false);
    vars.insert("adguard_app_ios", false);
    vars.insert("adguard_app_mac", false);
    vars.insert("adguard_app_windows", false);
    vars.insert("adguard_ext_android_cb", false);
    vars.insert("adguard_ext_chromium", true);
    vars.insert("adguard_ext_edge", false);
    vars.insert("adguard_ext_firefox", false);
    vars.insert("adguard_ext_opera", true);
    vars.insert("adguard_ext_safari", false);

    let mut stack: Vec<IfState> = Vec::new();
    let mut out = String::with_capacity(raw.len());

    for line in raw.lines() {
        let trimmed = line.trim();
        let top = *stack.last().unwrap_or(&IfState::Normal);

        if let Some(rest) = trimmed.strip_prefix("!#if ") {
            if top == IfState::IfFalse {
                stack.push(IfState::IfFalse);
                continue;
            }
            let expr = rest.trim();
            let (negate, var_name) = if let Some(v) = expr.strip_prefix('!') {
                (true, v.trim())
            } else {
                (false, expr)
            };
            match vars.get(var_name) {
                Some(&val) => {
                    let cond = if negate { !val } else { val };
                    stack.push(if cond { IfState::IfTrue } else { IfState::IfFalse });
                }
                None => stack.push(IfState::IfUnknown),
            }
            continue;
        }

        if trimmed == "!#else" {
            if let Some(prev) = stack.pop() {
                let next = match prev {
                    IfState::IfTrue => IfState::IfFalse,
                    IfState::IfFalse => IfState::IfTrue,
                    other => other,
                };
                stack.push(next);
            }
            continue;
        }

        if trimmed == "!#endif" {
            let _ = stack.pop();
            continue;
        }

        if top == IfState::IfFalse {
            continue;
        }

        out.push_str(trimmed);
        out.push('\n');
    }

    out
}

fn is_cosmetic_or_comment(line: &str) -> bool {
    line.is_empty()
        || line.starts_with('!')
        || line.starts_with('[')
        || line.contains("##")
        || line.contains("#@#")
        || line.contains("#?#")
        || line.contains("#$#")
        || line.contains("#@$#")
}

fn extract_popup_rules(preprocessed: &str) -> String {
    let mut popup_out = String::new();
    for raw_line in preprocessed.lines() {
        let line = raw_line.trim();
        if is_cosmetic_or_comment(line) {
            continue;
        }
        let Some(dollar_idx) = line.rfind('$') else {
            continue;
        };
        let pattern = &line[..dollar_idx];
        let opts_raw = &line[dollar_idx + 1..];
        let opts: Vec<&str> = opts_raw
            .split(',')
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
            .collect();

        let has_popup = opts.iter().any(|o| {
            o.eq_ignore_ascii_case("popup")
                || o.eq_ignore_ascii_case("popunder")
                || o.eq_ignore_ascii_case("all")
        }) || (line.starts_with("@@") && opts.iter().any(|o| o.eq_ignore_ascii_case("document")));
        if !has_popup || opts.iter().any(|o| o.eq_ignore_ascii_case("~popup")) {
            continue;
        }

        let remaining: Vec<&str> = opts
            .into_iter()
            .filter(|o| {
                !o.eq_ignore_ascii_case("popup")
                    && !o.eq_ignore_ascii_case("popunder")
                    && !o.eq_ignore_ascii_case("all")
                    && !o.eq_ignore_ascii_case("document")
            })
            .collect();

        popup_out.push_str(pattern);
        if !remaining.is_empty() {
            popup_out.push('$');
            popup_out.push_str(&remaining.join(","));
        }
        popup_out.push('\n');
    }
    popup_out
}

fn jstring_to_rust(env: &mut JNIEnv, input: &JString) -> Option<String> {
    if input.is_null() {
        return None;
    }
    env.get_string(input).ok().map(|s| s.into())
}

fn jstring_array_to_vec(env: &mut JNIEnv, arr: &JObjectArray) -> Vec<String> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = env.get_array_length(arr).unwrap_or(0);
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for i in 0..len {
        if let Ok(elem) = env.get_object_array_element(arr, i) {
            let jstr = JString::from(elem);
            if let Some(s) = jstring_to_rust(env, &jstr) {
                if !s.is_empty() {
                    out.push(s);
                }
            }
        }
    }
    out
}

fn parse_resources_json(resources_json: &str) -> Vec<Resource> {
    if resources_json.trim().is_empty() {
        return Vec::new();
    }
    serde_json::from_str::<Vec<Resource>>(resources_json).unwrap_or_default()
}

fn build_engine_from_lists(
    lists: Vec<String>,
    trusted_flags: Option<Vec<bool>>,
    resources_json: Option<String>,
    optimize: bool,
) -> (Engine, Option<Engine>) {
    let mut filter_set = FilterSet::new(false);
    let mut popup_filter_set = FilterSet::new(false);
    let mut popup_count = 0usize;

    for (idx, list_text) in lists.into_iter().enumerate() {
        let is_trusted = trusted_flags
            .as_ref()
            .and_then(|v| v.get(idx).copied())
            .unwrap_or(true);
        let opts = ParseOptions {
            format: FilterFormat::Standard,
            permissions: if is_trusted {
                PermissionMask::from_bits(TRUSTED_PERMISSION_MASK)
            } else {
                PermissionMask::default()
            },
            ..ParseOptions::default()
        };
        let preprocessed = preprocess_filter_list(&list_text);
        let popup_chunk = extract_popup_rules(&preprocessed);
        if !popup_chunk.is_empty() {
            popup_count += popup_chunk.lines().count();
            popup_filter_set.add_filter_list(popup_chunk, opts);
        }
        filter_set.add_filter_list(preprocessed, opts);
    }

    let mut engine = if optimize {
        Engine::new_with_filter_set(filter_set)
    } else {
        Engine::new_with_filter_set_no_optimize(filter_set)
    };

    if let Some(res_json) = resources_json {
        let resources = parse_resources_json(&res_json);
        if !resources.is_empty() {
            engine.use_resources(resources);
        }
    }

    let popup_engine = if popup_count > 0 {
        Some(Engine::new_with_filter_set(popup_filter_set))
    } else {
        None
    };

    (engine, popup_engine)
}

unsafe fn get_handle_ref<'a>(ptr: jlong) -> Option<&'a AdBlockEngineHandle> {
    if ptr == 0 {
        None
    } else {
        Some(&*(ptr as *const AdBlockEngineHandle))
    }
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeGetEngineVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let info = concat!(
        "brave-adblock-rust/",
        env!("CARGO_PKG_VERSION"),
        " (adblock-0.13.6, full-catalog+popup+sabr)"
    );
    env.new_string(info)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeCreateEngineFromLists(
    mut env: JNIEnv,
    _class: JClass,
    lists: JObjectArray,
    resources_json: JString,
    optimize: jboolean,
) -> jlong {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let list_vec = jstring_array_to_vec(&mut env, &lists);
        let res_str = jstring_to_rust(&mut env, &resources_json);
        let (engine, popup_engine) =
            build_engine_from_lists(list_vec, None, res_str, optimize == JNI_TRUE);
        let boxed = Box::new(AdBlockEngineHandle {
            engine: RwLock::new(engine),
            popup_engine: RwLock::new(popup_engine),
        });
        Box::into_raw(boxed) as jlong
    }));
    result.unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeCreateEngineFromDat(
    mut env: JNIEnv,
    _class: JClass,
    dat_bytes: JByteArray,
    resources_json: JString,
) -> jlong {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let bytes = match env.convert_byte_array(&dat_bytes) {
            Ok(b) => b,
            Err(_) => return 0 as jlong,
        };
        let res_str = jstring_to_rust(&mut env, &resources_json);
        let mut engine = Engine::default();
        if engine.deserialize(&bytes).is_err() {
            return 0 as jlong;
        }
        if let Some(rj) = res_str {
            let resources = parse_resources_json(&rj);
            if !resources.is_empty() {
                engine.use_resources(resources);
            }
        }
        let boxed = Box::new(AdBlockEngineHandle {
            engine: RwLock::new(engine),
            popup_engine: RwLock::new(None),
        });
        Box::into_raw(boxed) as jlong
    }));
    result.unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeLoadPopupDat(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    popup_dat_bytes: JByteArray,
) -> jboolean {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return JNI_FALSE,
        };
        let bytes = match env.convert_byte_array(&popup_dat_bytes) {
            Ok(b) => b,
            Err(_) => return JNI_FALSE,
        };
        let mut popup_engine = Engine::default();
        if popup_engine.deserialize(&bytes).is_err() {
            return JNI_FALSE;
        }
        if let Ok(mut guard) = h.popup_engine.write() {
            *guard = Some(popup_engine);
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeHotSwapFromLists(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    lists: JObjectArray,
    custom_rules: JString,
    resources_json: JString,
    optimize: jboolean,
) -> jboolean {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return JNI_FALSE,
        };
        let mut list_vec = jstring_array_to_vec(&mut env, &lists);
        let mut trusted_flags = vec![true; list_vec.len()];
        if let Some(custom) = jstring_to_rust(&mut env, &custom_rules) {
            if !custom.trim().is_empty() {
                list_vec.push(custom);
                trusted_flags.push(true);
            }
        }
        let res_str = jstring_to_rust(&mut env, &resources_json);
        let (new_engine, new_popup_engine) = build_engine_from_lists(
            list_vec,
            Some(trusted_flags),
            res_str,
            optimize == JNI_TRUE,
        );
        if let Ok(mut guard) = h.engine.write() {
            *guard = new_engine;
            if let Ok(mut pguard) = h.popup_engine.write() {
                if new_popup_engine.is_some() {
                    *pguard = new_popup_engine;
                }
            }
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeHotSwapFromDatAndCustomRules(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    dat_bytes: JByteArray,
    resources_json: JString,
) -> jboolean {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return JNI_FALSE,
        };
        let bytes = match env.convert_byte_array(&dat_bytes) {
            Ok(b) => b,
            Err(_) => return JNI_FALSE,
        };
        let res_str = jstring_to_rust(&mut env, &resources_json);
        let mut new_engine = Engine::default();
        if new_engine.deserialize(&bytes).is_err() {
            return JNI_FALSE;
        }
        if let Some(rj) = res_str {
            let resources = parse_resources_json(&rj);
            if !resources.is_empty() {
                new_engine.use_resources(resources);
            }
        }
        if let Ok(mut guard) = h.engine.write() {
            *guard = new_engine;
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeSerializeEngine(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return std::ptr::null_mut(),
        };
        let guard = match h.engine.read() {
            Ok(g) => g,
            Err(_) => return std::ptr::null_mut(),
        };
        let serialized = guard.serialize();
        env.byte_array_from_slice(&serialized)
            .map(|arr| arr.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeSerializePopupEngine(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return std::ptr::null_mut(),
        };
        let guard = match h.popup_engine.read() {
            Ok(g) => g,
            Err(_) => return std::ptr::null_mut(),
        };
        let Some(ref p_eng) = *guard else {
            return std::ptr::null_mut();
        };
        let serialized = p_eng.serialize();
        env.byte_array_from_slice(&serialized)
            .map(|arr| arr.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeUseResourcesJson(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    resources_json: JString,
) -> jboolean {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return JNI_FALSE,
        };
        let res_str = match jstring_to_rust(&mut env, &resources_json) {
            Some(s) => s,
            None => return JNI_FALSE,
        };
        let resources = parse_resources_json(&res_str);
        if let Ok(mut guard) = h.engine.write() {
            guard.use_resources(resources);
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeCheckPopupRequest(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
    source_url: JString,
    is_popup_window: jboolean,
) -> jstring {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return std::ptr::null_mut(),
        };
        let url_str = match jstring_to_rust(&mut env, &url) {
            Some(s) => s,
            None => return std::ptr::null_mut(),
        };
        let src_str = jstring_to_rust(&mut env, &source_url).unwrap_or_default();

        let request = match Request::new(&url_str, &src_str, "document", "get") {
            Ok(r) => r,
            Err(_) => return std::ptr::null_mut(),
        };

        // 1. Check dedicated `$popup` / `$popunder` / `$all` Flatbuffer engine first
        if let Ok(pguard) = h.popup_engine.read() {
            if let Some(ref p_eng) = *pguard {
                let res = p_eng.check_network_request(&request);
                if res.should_block() {
                    let rule = res
                        .filter
                        .as_ref()
                        .and_then(|f| f.raw_line.as_deref())
                        .unwrap_or("popup_rule");
                    return env
                        .new_string(rule)
                        .map(|s| s.into_raw())
                        .unwrap_or(std::ptr::null_mut());
                }
            }
        }

        // 2. Check main engine `$document` / `$all` rules, and for genuine cross-origin popups check `$sub_frame` ad domains
        if let Ok(guard) = h.engine.read() {
            let res = guard.check_network_request(&request);
            if res.should_block() {
                let rule = res
                    .filter
                    .as_ref()
                    .and_then(|f| f.raw_line.as_deref())
                    .unwrap_or("document_rule");
                return env
                    .new_string(rule)
                    .map(|s| s.into_raw())
                    .unwrap_or(std::ptr::null_mut());
            }

            if is_popup_window == JNI_TRUE {
                if let Ok(sub_req) = Request::new(&url_str, &src_str, "sub_frame", "get") {
                    if sub_req.is_third_party {
                        let sub_res = guard.check_network_request(&sub_req);
                        if sub_res.should_block() {
                            return env
                                .new_string("popup_3p_ad_domain")
                                .map(|s| s.into_raw())
                                .unwrap_or(std::ptr::null_mut());
                        }
                    }
                }
            }
        }

        std::ptr::null_mut()
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeCheckNetworkRequest(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
    source_url: JString,
    request_type: JString,
    method: JString,
) -> jobjectArray {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return std::ptr::null_mut(),
        };
        let url_str = match jstring_to_rust(&mut env, &url) {
            Some(s) => s,
            None => return std::ptr::null_mut(),
        };
        let src_str = jstring_to_rust(&mut env, &source_url).unwrap_or_default();
        let req_type_str =
            jstring_to_rust(&mut env, &request_type).unwrap_or_else(|| "other".to_string());
        let method_str = jstring_to_rust(&mut env, &method).unwrap_or_else(|| "get".to_string());

        let request = match Request::new(&url_str, &src_str, &req_type_str, &method_str) {
            Ok(r) => r,
            Err(_) => return std::ptr::null_mut(),
        };

        let guard = match h.engine.read() {
            Ok(g) => g,
            Err(_) => return std::ptr::null_mut(),
        };

        let res = guard.check_network_request(&request);
        let should_block = res.should_block();

        if !should_block && res.redirect.is_none() && res.rewritten_url.is_none() {
            return std::ptr::null_mut();
        }

        let str_class = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => return std::ptr::null_mut(),
        };
        let empty = match env.new_string("") {
            Ok(s) => s,
            Err(_) => return std::ptr::null_mut(),
        };
        let arr = match env.new_object_array(6, str_class, &empty) {
            Ok(a) => a,
            Err(_) => return std::ptr::null_mut(),
        };

        let values = [
            if should_block { "1" } else { "0" },
            if res.important { "1" } else { "0" },
            res.redirect.as_deref().unwrap_or(""),
            res.rewritten_url.as_deref().unwrap_or(""),
            res.filter
                .as_ref()
                .and_then(|f| f.raw_line.as_deref())
                .unwrap_or(""),
            res.exception
                .as_ref()
                .and_then(|e| e.raw_line.as_deref())
                .unwrap_or(""),
        ];

        for (i, v) in values.iter().enumerate() {
            if !v.is_empty() {
                if let Ok(js) = env.new_string(v) {
                    let _ = env.set_object_array_element(&arr, i as i32, js);
                }
            }
        }

        arr.into_raw()
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeGetUrlCosmeticResources(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
) -> jobjectArray {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return std::ptr::null_mut(),
        };
        let url_str = match jstring_to_rust(&mut env, &url) {
            Some(s) => s,
            None => return std::ptr::null_mut(),
        };
        let guard = match h.engine.read() {
            Ok(g) => g,
            Err(_) => return std::ptr::null_mut(),
        };

        let cosmetic = guard.url_cosmetic_resources(&url_str);
        let invocations = guard.url_scriptlet_invocations(&url_str);
        let invocations_vec: Vec<Vec<String>> = invocations
            .into_iter()
            .map(|(name, args)| {
                let mut row = Vec::with_capacity(1 + args.len());
                row.push(name);
                row.extend(args);
                row
            })
            .collect();
        let scriptlet_calls_json = if invocations_vec.is_empty() {
            String::new()
        } else {
            serde_json::to_string(&invocations_vec).unwrap_or_default()
        };

        let hide_joined = cosmetic
            .hide_selectors
            .iter()
            .cloned()
            .collect::<Vec<_>>()
            .join("\n");
        let exceptions_joined = cosmetic
            .exceptions
            .iter()
            .cloned()
            .collect::<Vec<_>>()
            .join("\n");
        let procedural_json = if cosmetic.procedural_actions.is_empty() {
            String::new()
        } else {
            let items: Vec<&str> = cosmetic
                .procedural_actions
                .iter()
                .map(|s| s.as_str())
                .collect();
            format!("[{}]", items.join(","))
        };

        let str_class = match env.find_class("java/lang/String") {
            Ok(c) => c,
            Err(_) => return std::ptr::null_mut(),
        };
        let empty = match env.new_string("") {
            Ok(s) => s,
            Err(_) => return std::ptr::null_mut(),
        };
        let arr = match env.new_object_array(6, str_class, &empty) {
            Ok(a) => a,
            Err(_) => return std::ptr::null_mut(),
        };

        let fields = [
            hide_joined.as_str(),
            cosmetic.injected_script.as_str(),
            if cosmetic.generichide { "1" } else { "0" },
            procedural_json.as_str(),
            exceptions_joined.as_str(),
            scriptlet_calls_json.as_str(),
        ];

        for (i, v) in fields.iter().enumerate() {
            if !v.is_empty() {
                if let Ok(js) = env.new_string(v) {
                    let _ = env.set_object_array_element(&arr, i as i32, js);
                }
            }
        }

        arr.into_raw()
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeHiddenClassIdSelectors(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    classes: JObjectArray,
    ids: JObjectArray,
    exceptions_joined: JString,
) -> jstring {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return std::ptr::null_mut(),
        };
        let class_vec = jstring_array_to_vec(&mut env, &classes);
        let id_vec = jstring_array_to_vec(&mut env, &ids);
        if class_vec.is_empty() && id_vec.is_empty() {
            return std::ptr::null_mut();
        }
        let exc_str = jstring_to_rust(&mut env, &exceptions_joined).unwrap_or_default();
        let exceptions: HashSet<String> = exc_str
            .lines()
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .collect();

        let guard = match h.engine.read() {
            Ok(g) => g,
            Err(_) => return std::ptr::null_mut(),
        };

        let selectors = guard.hidden_class_id_selectors(&class_vec, &id_vec, &exceptions);
        if selectors.is_empty() {
            return std::ptr::null_mut();
        }
        let joined = selectors.join("\n");
        env.new_string(joined)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeGetCspDirectives(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    url: JString,
    source_url: JString,
    request_type: JString,
) -> jstring {
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let h = match unsafe { get_handle_ref(handle) } {
            Some(h) => h,
            None => return std::ptr::null_mut(),
        };
        let url_str = match jstring_to_rust(&mut env, &url) {
            Some(s) => s,
            None => return std::ptr::null_mut(),
        };
        let src_str = jstring_to_rust(&mut env, &source_url).unwrap_or_else(|| url_str.clone());
        let req_type =
            jstring_to_rust(&mut env, &request_type).unwrap_or_else(|| "document".to_string());
        let request = match Request::new(&url_str, &src_str, &req_type, "get") {
            Ok(r) => r,
            Err(_) => return std::ptr::null_mut(),
        };
        let guard = match h.engine.read() {
            Ok(g) => g,
            Err(_) => return std::ptr::null_mut(),
        };
        let Some(csp) = guard.get_csp_directives(&request) else {
            return std::ptr::null_mut();
        };
        if csp.trim().is_empty() {
            return std::ptr::null_mut();
        }
        env.new_string(csp)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_swift_browser_adblockrustengine_nativebridge_BraveAdBlockNativeBridge_nativeDestroyEngine(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let _ = panic::catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            unsafe {
                drop(Box::from_raw(handle as *mut AdBlockEngineHandle));
            }
        }
    }));
}
