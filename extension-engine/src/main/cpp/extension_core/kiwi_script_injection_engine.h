#ifndef KIWI_SCRIPT_INJECTION_ENGINE_H
#define KIWI_SCRIPT_INJECTION_ENGINE_H

#include "kiwi_url_pattern_matcher.h"
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace swift::extension {

/**
 * Native C++17 mirror of Chromium/Kiwi's `extensions::ScriptInjection` + `UserScriptSet`.
 *
 * Indexes content-script & user-script definitions per extension with pre-parsed
 * URLPattern matchers, performs O(1) extension disable/uninstall purges with
 * monotonic generation bumping, and resolves eligible scripts for `(url, runAt, isMainFrame)`.
 */
struct KiwiContentScriptRule {
    std::string extensionId;
    std::string scriptId;
    std::string runAt;   // document_start | document_end | document_idle
    std::string world;   // ISOLATED | MAIN | USER_SCRIPT
    bool allFrames = false;
    bool matchAboutBlank = false;
    bool cssOnly = false;
    std::vector<KiwiParsedUrlPattern> matches;
    std::vector<KiwiParsedUrlPattern> excludeMatches;
    std::vector<std::string> includeGlobs;
    std::vector<std::string> excludeGlobs;
};

class KiwiScriptInjectionEngine {
public:
    static KiwiScriptInjectionEngine& GetInstance();

    void RegisterScriptRule(const std::string& extensionId,
                            const std::string& scriptId,
                            const std::string& runAt,
                            const std::string& world,
                            bool allFrames,
                            bool matchAboutBlank,
                            bool cssOnly,
                            const std::vector<std::string>& matches,
                            const std::vector<std::string>& excludeMatches,
                            const std::vector<std::string>& includeGlobs,
                            const std::vector<std::string>& excludeGlobs);

    uint64_t UnregisterExtensionScripts(const std::string& extensionId);
    void ClearAll();

    std::vector<std::string> MatchScriptIds(const std::string& url,
                                            const std::string& runAt,
                                            bool isMainFrame,
                                            int frameWidthPx,
                                            int frameHeightPx) const;

    uint64_t GetGeneration() const;
    size_t RegisteredRuleCount() const;

private:
    KiwiScriptInjectionEngine() = default;
    ~KiwiScriptInjectionEngine() = default;

    mutable std::mutex m_mutex;
    uint64_t m_generation = 1;
    std::unordered_map<std::string, std::vector<KiwiContentScriptRule>> m_rulesByExtension;
};

} // namespace swift::extension

#endif // KIWI_SCRIPT_INJECTION_ENGINE_H
