use std::collections::{HashMap, HashSet};
use std::env;
use std::fs;
use std::path::PathBuf;

use adblock::Engine;
use adblock::lists::{FilterFormat, FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::resource_assembler::assemble_web_accessible_resources;
use adblock::resources::{PermissionMask, Resource};

const TRUSTED_PERM: u8 = 0xFF;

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
                None => {
                    stack.push(IfState::IfUnknown);
                }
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

/// Extracts `$popup` / `$popunder` rules into popup_rules (`popup` token stripped) so
/// a dedicated popup `adblock::Engine` can evaluate window.open / target=_blank / redirect clicks.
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
        if !has_popup {
            continue;
        }

        // Ignore negated `~popup` for popup-only blocklist unless exception
        if opts.iter().any(|o| o.eq_ignore_ascii_case("~popup")) {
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

        // Rewrite `||foo.com^` or `*` for document/popup evaluation inside popup_engine
        popup_out.push_str(pattern);
        if !remaining.is_empty() {
            popup_out.push('$');
            popup_out.push_str(&remaining.join(","));
        }
        popup_out.push('\n');
    }
    popup_out
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.len() < 7 {
        eprintln!(
            "Usage: adblock_dat_builder <lists_dir> <ubo_repo_dir> <merged_scriptlets_json> <out_dat> <out_popup_dat> <out_resources_json>"
        );
        std::process::exit(1);
    }

    let lists_dir = PathBuf::from(&args[1]);
    let ubo_repo_dir = PathBuf::from(&args[2]);
    let merged_scriptlets_path = PathBuf::from(&args[3]);
    let out_dat = PathBuf::from(&args[4]);
    let out_popup_dat = PathBuf::from(&args[5]);
    let out_res = PathBuf::from(&args[6]);

    // 1. Reuse existing pre-built resources.json if ubo_repo_dir == "--existing-res", or assemble from uBlock + merged scriptlets
    let resources: Vec<Resource> = if args[2] == "--existing-res" {
        let existing_raw = fs::read_to_string(&args[3]).expect("read existing resources.json");
        serde_json::from_str(&existing_raw).expect("parse existing resources.json")
    } else {
        let mut res_list: Vec<Resource> = assemble_web_accessible_resources(
            &ubo_repo_dir.join("src/web_accessible_resources"),
            &ubo_repo_dir.join("src/js/redirect-resources.js"),
        )
        .into_iter()
        .filter(|r| r.name != "google-ima-dai.js")
        .collect();

        let mut existing_names: HashSet<String> = res_list
            .iter()
            .flat_map(|r| std::iter::once(r.name.clone()).chain(r.aliases.clone()))
            .collect();

        let merged_raw =
            fs::read_to_string(&merged_scriptlets_path).expect("read merged_scriptlets_json");
        let merged_scriptlets: Vec<Resource> =
            serde_json::from_str(&merged_raw).expect("parse merged_scriptlets_json");

        let mut added_scriptlets = 0usize;
        for mut scriptlet in merged_scriptlets {
            if existing_names.contains(&scriptlet.name) {
                continue;
            }
            scriptlet
                .aliases
                .retain(|a| a != &scriptlet.name && !existing_names.contains(a));
            existing_names.insert(scriptlet.name.clone());
            for a in &scriptlet.aliases {
                existing_names.insert(a.clone());
            }
            res_list.push(scriptlet);
            added_scriptlets += 1;
        }

        let resources_json = serde_json::to_string(&res_list).expect("serialize resources json");
        fs::write(&out_res, &resources_json).expect("write resources.json");
        println!(
            "Wrote {} total resources ({} Brave/uBO scriptlets, {} bytes) to {:?}",
            res_list.len(),
            added_scriptlets,
            resources_json.len(),
            out_res
        );
        res_list
    };

    // 2. Full Brave Catalog Filter Lists (Core + Privacy + Mobile + Regional + Annoyances + Cookies + TrackParam + Brave Lists)
    let list_files = [
        "easylist.txt",
        "easyprivacy.txt",
        "indianlist.txt",
        "peter_lowe.txt",
        "ubo_filters.txt",
        "ubo_filters_2020.txt",
        "ubo_filters_2021.txt",
        "ubo_filters_2022.txt",
        "ubo_filters_2023.txt",
        "ubo_filters_2024.txt",
        "ubo_filters_2025.txt",
        "ubo_filters_2026.txt",
        "ubo_filters_general.txt",
        "ubo_filters_mobile.txt",
        "ubo_badware.txt",
        "ubo_resource_abuse.txt",
        "ubo_privacy.txt",
        "ubo_privacy_removeparam.txt",
        "ubo_quick_fixes.txt",
        "ubo_unbreak.txt",
        "ubo_link_shorteners.txt",
        "ubo_annoyances_others.txt",
        "ubo_annoyances_cookies.txt",
        "adguard_trackparam.txt",
        "admiral_trackers.txt",
        "urlhaus.txt",
        "brave_root_unbreak.txt",
        "brave_specific.txt",
        "brave_android.txt",
        "brave_social.txt",
        "brave_sugarcoat.txt",
        "brave_unbreak.txt",
        "brave_firstparty.txt",
        "brave_firstparty_regional.txt",
        "brave_firstparty_cname.txt",
        "brave_cookie_specific.txt",
        "brave_experimental.txt",
        "fanboy_annoyance.txt",
        "fanboy_cookiemonster.txt",
        "fanboy_newsletter.txt",
        "fanboy_mobile_notifications.txt",
        "fanboy_ai_suggestions.txt",
        "fanboy_social.txt",
        "adguard_base.txt",
        "adguard_mobile.txt",
        "adguard_popups.txt",
        "adguard_annoyances.txt",
    ];

    let mut filter_set = FilterSet::new(false);
    let mut popup_filter_set = FilterSet::new(false);
    let mut total_lines = 0usize;
    let mut popup_lines = 0usize;

    for filename in &list_files {
        let p = lists_dir.join(filename);
        if p.exists() {
            let raw = fs::read_to_string(&p).expect("read filter list");
            let preprocessed = preprocess_filter_list(&raw);
            let popup_chunk = extract_popup_rules(&preprocessed);
            let p_count = popup_chunk.lines().count();
            popup_lines += p_count;
            if p_count > 0 {
                popup_filter_set.add_filter_list(
                    popup_chunk,
                    ParseOptions {
                        format: FilterFormat::Standard,
                        permissions: PermissionMask::from_bits(TRUSTED_PERM),
                        ..ParseOptions::default()
                    },
                );
            }

            let count = preprocessed.lines().count();
            total_lines += count;
            println!("Adding list {filename} ({count} preprocessed lines, {p_count} popup rules)");
            filter_set.add_filter_list(
                preprocessed,
                ParseOptions {
                    format: FilterFormat::Standard,
                    permissions: PermissionMask::from_bits(TRUSTED_PERM),
                    ..ParseOptions::default()
                },
            );
        } else {
            eprintln!("Warning: list not found {p:?}");
        }
    }

    // Ensure YouTube SABR anti-spinner fix, background play update, oad= blocking, and mid-roll ad/ad_break stripping apply across m.youtube.com, www.youtube.com, and tv.youtube.com
    let supplemental_rules = r#"
www.youtube.com,m.youtube.com,tv.youtube.com,youtube-nocookie.com##+js(brave-yt-sabr-fix)
www.youtube.com,m.youtube.com,tv.youtube.com##+js(brave-fix)
||googlevideo.com/videoplayback*oad=$xhr,media,ping,other
m.youtube.com,www.youtube.com##+js(set-constant, ytInitialPlayerResponse.adBreakHeartbeatParams, undefined)
m.youtube.com##+js(json-prune, playerResponse.adPlacements playerResponse.playerAds playerResponse.adSlots playerResponse.adBreakHeartbeatParams adPlacements playerAds adSlots adBreakHeartbeatParams)
m.youtube.com##+js(json-prune-fetch-response, adPlacements adSlots playerAds adBreakHeartbeatParams playerResponse.adPlacements playerResponse.playerAds playerResponse.adSlots playerResponse.adBreakHeartbeatParams [].playerResponse.adPlacements [].playerResponse.adSlots [].playerResponse.playerAds, , propsToMatch, /\/youtubei\/v1\/(?:player|next|browse|get_watch|ad_break|reel_watch_sequence)/)
m.youtube.com##+js(json-prune-xhr-response, adPlacements adSlots playerAds adBreakHeartbeatParams playerResponse.adPlacements playerResponse.playerAds playerResponse.adSlots [].playerResponse.adPlacements [].playerResponse.adSlots, , propsToMatch, /\/youtubei\/v1\/(?:player|next|browse|get_watch|ad_break|reel_watch_sequence)/)
m.youtube.com##+js(trusted-replace-xhr-response, /"adPlacements.*?("adSlots"|"adBreakHeartbeatParams")/gms, $1, /\/player(?:\?.+)?$|get_watch|ad_break/)
m.youtube.com##+js(trusted-rpfr, /"(adPlacements|adSlots|playerAds|adBreakHeartbeatParams)"/g, '"__pruned_$1"', /player|get_watch|ad_break/)
"#;
    filter_set.add_filter_list(
        supplemental_rules.to_string(),
        ParseOptions {
            format: FilterFormat::Standard,
            permissions: PermissionMask::from_bits(TRUSTED_PERM),
            ..ParseOptions::default()
        },
    );

    println!(
        "Compiling {total_lines} preprocessed lines + {popup_lines} popup rules..."
    );
    let mut engine = Engine::new_with_filter_set(filter_set);
    engine.use_resources(resources);

    let popup_engine = Engine::new_with_filter_set(popup_filter_set);

    // Verification suite: YouTube, xHamster, and clean sites
    assert!(
        engine
            .check_network_request(
                &Request::new(
                    "https://googleads.g.doubleclick.net/pagead/id",
                    "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
                    "xhr",
                    "get",
                )
                .unwrap()
            )
            .should_block(),
        "Doubleclick XHR on YouTube must block"
    );

    assert!(
        !engine
            .check_network_request(
                &Request::new(
                    "https://m.youtube.com/s/player/12345/base.js",
                    "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
                    "script",
                    "get",
                )
                .unwrap()
            )
            .should_block(),
        "YouTube player base.js must NOT be blocked!"
    );

    assert!(
        !engine
            .check_network_request(
                &Request::new(
                    "https://m.youtube.com/youtubei/v1/player?key=abc",
                    "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
                    "xhr",
                    "post",
                )
                .unwrap()
            )
            .should_block(),
        "YouTube /youtubei/v1/player XHR must NOT be blocked (pruned via scriptlet instead)!"
    );

    assert!(
        !engine
            .check_network_request(
                &Request::new(
                    "https://en.wikipedia.org/wiki/Ad_blocking",
                    "https://en.wikipedia.org/wiki/Ad_blocking",
                    "document",
                    "get",
                )
                .unwrap()
            )
            .should_block(),
        "Clean Wikipedia document must NOT be blocked!"
    );

    // Check YouTube cosmetic + SABR injection
    let m_yt_cosmetic = engine.url_cosmetic_resources("https://m.youtube.com/watch?v=dQw4w9WgXcQ");
    println!(
        "m.youtube.com cosmetic: {} hide selectors, {} bytes injected script, {} procedural, generichide={}",
        m_yt_cosmetic.hide_selectors.len(),
        m_yt_cosmetic.injected_script.len(),
        m_yt_cosmetic.procedural_actions.len(),
        m_yt_cosmetic.generichide
    );
    assert!(
        m_yt_cosmetic.injected_script.contains("backoffTimeMs")
            || m_yt_cosmetic.injected_script.contains("isInlinePlaybackNoAd"),
        "m.youtube.com injectedScript must contain brave-yt-sabr-fix!"
    );
    assert!(
        m_yt_cosmetic.injected_script.contains("jsonPruneFetchResponse")
            || m_yt_cosmetic.injected_script.contains("ubo"),
        "m.youtube.com injectedScript must contain real uBlock JSON/fetch pruners!"
    );

    // Check xHamster rules + popup engine
    let xh_cosmetic = engine.url_cosmetic_resources("https://xhamster.com/");
    println!(
        "xhamster.com cosmetic: {} hide selectors, {} bytes injected script, {} procedural, generichide={}",
        xh_cosmetic.hide_selectors.len(),
        xh_cosmetic.injected_script.len(),
        xh_cosmetic.procedural_actions.len(),
        xh_cosmetic.generichide
    );
    let xh_desi_cosmetic = engine.url_cosmetic_resources("https://xhamster.desi/");
    println!(
        "xhamster.desi cosmetic: {} hide selectors, {} bytes injected script, {} procedural",
        xh_desi_cosmetic.hide_selectors.len(),
        xh_desi_cosmetic.injected_script.len(),
        xh_desi_cosmetic.procedural_actions.len()
    );
    assert!(
        engine
            .check_network_request(
                &Request::new(
                    "https://xhamster.com/vast?zone=1",
                    "https://xhamster.com/videos/abc",
                    "xhr",
                    "get",
                )
                .unwrap()
            )
            .should_block(),
        "xHamster VAST XHR must block!"
    );
    assert!(
        popup_engine
            .check_network_request(
                &Request::new(
                    "https://wonder.xhamster.com/promo",
                    "https://xhamster.com/",
                    "document",
                    "get",
                )
                .unwrap()
            )
            .should_block(),
        "xHamster $popup domain must be caught by popup_engine!"
    );

    let serialized_main = engine.serialize();
    fs::write(&out_dat, &serialized_main).expect("write default_engine.dat");

    let serialized_popup = popup_engine.serialize();
    fs::write(&out_popup_dat, &serialized_popup).expect("write popup_engine.dat");

    println!(
        "Successfully wrote default_engine.dat ({} bytes) and popup_engine.dat ({} bytes)",
        serialized_main.len(),
        serialized_popup.len()
    );
}
