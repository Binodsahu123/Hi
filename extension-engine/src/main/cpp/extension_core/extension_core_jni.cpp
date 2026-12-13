#include <jni.h>
#include <cstdint>
#include <sstream>
#include <string>
#include <vector>

#include "isolated_world_manager.h"
#include "main_world_executor.h"
#include "kiwi_crx_stream_parser.h"
#include "kiwi_dnr_matcher.h"
#include "kiwi_extension_service_core.h"
#include "kiwi_script_injection_engine.h"
#include "kiwi_url_pattern_matcher.h"

namespace {
swift::extension::IsolatedWorldManager g_worlds;
swift::extension::MainWorldExecutor g_main_world_executor;

std::string JString(JNIEnv* env, jstring value) {
    if (!env || !value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars ? chars : "";
    if (chars) env->ReleaseStringUTFChars(value, chars);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return out;
}

jstring ToJString(JNIEnv* env, const std::string& value) {
    if (!env) return nullptr;
    if (value.empty()) {
        jstring empty = env->NewString(nullptr, 0);
        if (env->ExceptionCheck()) env->ExceptionClear();
        return empty;
    }
    std::vector<jchar> utf16;
    utf16.reserve(value.size());
    const unsigned char* bytes = reinterpret_cast<const unsigned char*>(value.data());
    const size_t len = value.size();
    size_t i = 0;
    while (i < len) {
        uint32_t cp = 0xFFFD;
        unsigned char c = bytes[i];
        if (c < 0x80) {
            cp = c;
            i += 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < len && (bytes[i + 1] & 0xC0) == 0x80) {
            uint32_t v = ((c & 0x1F) << 6) | (bytes[i + 1] & 0x3F);
            cp = (v >= 0x80) ? v : 0xFFFD;
            i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 && (bytes[i + 2] & 0xC0) == 0x80) {
            uint32_t v = ((c & 0x0F) << 12) | ((bytes[i + 1] & 0x3F) << 6) | (bytes[i + 2] & 0x3F);
            cp = (v >= 0x800 && (v < 0xD800 || v > 0xDFFF)) ? v : 0xFFFD;
            i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 &&
                   (bytes[i + 2] & 0xC0) == 0x80 &&
                   (bytes[i + 3] & 0xC0) == 0x80) {
            uint32_t v = ((c & 0x07) << 18) | ((bytes[i + 1] & 0x3F) << 12) |
                         ((bytes[i + 2] & 0x3F) << 6) | (bytes[i + 3] & 0x3F);
            cp = (v >= 0x10000 && v <= 0x10FFFF) ? v : 0xFFFD;
            i += 4;
        } else {
            i += 1;
        }
        if (cp <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    jstring res = env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
    if (env->ExceptionCheck()) env->ExceptionClear();
    return res;
}

std::vector<std::string> SplitPipeList(const std::string& raw) {
    std::vector<std::string> out;
    if (raw.empty()) return out;
    size_t start = 0;
    while (start <= raw.size()) {
        size_t pos = raw.find('\n', start);
        std::string item = (pos == std::string::npos) ? raw.substr(start) : raw.substr(start, pos - start);
        if (!item.empty()) out.push_back(std::move(item));
        if (pos == std::string::npos) break;
        start = pos + 1;
    }
    return out;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeGetWorldName(
    JNIEnv* env, jobject, jstring ext) {
    return ToJString(env, g_worlds.WorldNameForExtension(JString(env, ext)));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeValidateMainWorldScript(
    JNIEnv* env, jobject, jstring code) {
    return g_main_world_executor.ValidateJavaScript(JString(env, code)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeRegisterExtensionLifecycle(
    JNIEnv* env, jobject, jstring extId, jint manifestVersion, jboolean hasServiceWorker, jboolean enabled) {
    return swift::extension::KiwiExtensionServiceCore::GetInstance().RegisterOrUpdateExtension(
        JString(env, extId),
        static_cast<int32_t>(manifestVersion),
        hasServiceWorker == JNI_TRUE,
        enabled == JNI_TRUE);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeDisableExtensionImmediately(
    JNIEnv* env, jobject, jstring extId) {
    return swift::extension::KiwiExtensionServiceCore::GetInstance().DisableExtensionImmediately(
        JString(env, extId)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeRemoveExtensionImmediately(
    JNIEnv* env, jobject, jstring extId) {
    return swift::extension::KiwiExtensionServiceCore::GetInstance().RemoveExtensionImmediately(
        JString(env, extId)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeMatchesUrlPattern(
    JNIEnv* env, jobject, jstring pattern, jstring url) {
    return swift::extension::KiwiUrlPatternMatcher::MatchesPattern(
        JString(env, pattern), JString(env, url)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeInspectPackageFile(
    JNIEnv* env, jobject, jstring filePath) {
    kiwi_crx_inspect_result_t info{};
    const int ok = kiwi_crx_inspect_file(JString(env, filePath).c_str(), &info);
    std::ostringstream oss;
    oss << "{\"valid\":" << (ok && info.valid ? "true" : "false")
        << ",\"format\":" << static_cast<int>(info.format)
        << ",\"version\":" << info.version
        << ",\"zipOffset\":" << info.zip_offset
        << ",\"archiveSize\":" << info.archive_size
        << "}";
    return ToJString(env, oss.str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeRegisterScriptRule(
    JNIEnv* env,
    jobject,
    jstring extId,
    jstring scriptId,
    jstring runAt,
    jstring world,
    jboolean allFrames,
    jboolean matchAboutBlank,
    jboolean cssOnly,
    jstring matchesJoined,
    jstring excludeMatchesJoined,
    jstring includeGlobsJoined,
    jstring excludeGlobsJoined) {
    swift::extension::KiwiScriptInjectionEngine::GetInstance().RegisterScriptRule(
        JString(env, extId),
        JString(env, scriptId),
        JString(env, runAt),
        JString(env, world),
        allFrames == JNI_TRUE,
        matchAboutBlank == JNI_TRUE,
        cssOnly == JNI_TRUE,
        SplitPipeList(JString(env, matchesJoined)),
        SplitPipeList(JString(env, excludeMatchesJoined)),
        SplitPipeList(JString(env, includeGlobsJoined)),
        SplitPipeList(JString(env, excludeGlobsJoined)));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeMatchScripts(
    JNIEnv* env,
    jobject,
    jstring url,
    jstring runAt,
    jboolean isMainFrame,
    jint frameWidthPx,
    jint frameHeightPx) {
    auto ids = swift::extension::KiwiScriptInjectionEngine::GetInstance().MatchScriptIds(
        JString(env, url),
        JString(env, runAt),
        isMainFrame == JNI_TRUE,
        static_cast<int>(frameWidthPx),
        static_cast<int>(frameHeightPx));
    std::string joined;
    for (size_t i = 0; i < ids.size(); ++i) {
        if (i > 0) joined.push_back('\n');
        joined += ids[i];
    }
    return ToJString(env, joined);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_swift_browser_extensionengine_nativecore_NativeExtensionCoreBridge_nativeGetCoreStatusJson(
    JNIEnv* env, jobject) {
    return ToJString(env, swift::extension::KiwiExtensionServiceCore::GetInstance().BuildStatusJson());
}

jint JNI_OnLoad(JavaVM*, void*) {
    return JNI_VERSION_1_6;
}
