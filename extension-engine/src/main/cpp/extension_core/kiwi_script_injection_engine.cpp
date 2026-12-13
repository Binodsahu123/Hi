#include "kiwi_script_injection_engine.h"

#include <algorithm>
#include <cctype>

namespace swift::extension {

namespace {
std::string LowerAscii(std::string s) {
    for (char& c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return s;
}
} // namespace

KiwiScriptInjectionEngine& KiwiScriptInjectionEngine::GetInstance() {
    static KiwiScriptInjectionEngine* instance = new KiwiScriptInjectionEngine();
    return *instance;
}

void KiwiScriptInjectionEngine::RegisterScriptRule(const std::string& extensionId,
                                                   const std::string& scriptId,
                                                   const std::string& runAt,
                                                   const std::string& world,
                                                   bool allFrames,
                                                   bool matchAboutBlank,
                                                   bool cssOnly,
                                                   const std::vector<std::string>& matches,
                                                   const std::vector<std::string>& excludeMatches,
                                                   const std::vector<std::string>& includeGlobs,
                                                   const std::vector<std::string>& excludeGlobs) {
    if (extensionId.empty() || scriptId.empty()) return;

    KiwiContentScriptRule rule;
    rule.extensionId = extensionId;
    rule.scriptId = scriptId;
    rule.runAt = LowerAscii(runAt.empty() ? "document_idle" : runAt);
    rule.world = world.empty() ? "ISOLATED" : world;
    rule.allFrames = allFrames;
    rule.matchAboutBlank = matchAboutBlank;
    rule.cssOnly = cssOnly;
    rule.includeGlobs = includeGlobs;
    rule.excludeGlobs = excludeGlobs;
    for (const auto& m : matches) {
        auto parsed = KiwiUrlPatternMatcher::ParseMatchPattern(m);
        if (parsed.valid) rule.matches.push_back(std::move(parsed));
    }
    for (const auto& ex : excludeMatches) {
        auto parsed = KiwiUrlPatternMatcher::ParseMatchPattern(ex);
        if (parsed.valid) rule.excludeMatches.push_back(std::move(parsed));
    }
    if (rule.matches.empty()) return;

    std::lock_guard<std::mutex> lock(m_mutex);
    auto& list = m_rulesByExtension[extensionId];
    list.erase(std::remove_if(list.begin(), list.end(), [&](const KiwiContentScriptRule& r) {
        return r.scriptId == scriptId;
    }), list.end());
    list.push_back(std::move(rule));
    m_generation += 1;
}

uint64_t KiwiScriptInjectionEngine::UnregisterExtensionScripts(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_rulesByExtension.erase(extensionId);
    m_generation += 1;
    return m_generation;
}

void KiwiScriptInjectionEngine::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_rulesByExtension.clear();
    m_generation += 1;
}

std::vector<std::string> KiwiScriptInjectionEngine::MatchScriptIds(const std::string& url,
                                                                   const std::string& runAt,
                                                                   bool isMainFrame,
                                                                   int frameWidthPx,
                                                                   int frameHeightPx) const {
    const std::string targetRunAt = LowerAscii(runAt.empty() ? "document_idle" : runAt);
    const bool isAboutBlank = (url == "about:blank" || url.rfind("about:blank#", 0) == 0);
    const bool isHidden1x1Subframe = !isMainFrame && frameWidthPx >= 0 && frameHeightPx >= 0 &&
                                     frameWidthPx <= 1 && frameHeightPx <= 1;

    std::vector<std::string> out;
    std::lock_guard<std::mutex> lock(m_mutex);
    for (const auto& kv : m_rulesByExtension) {
        for (const auto& rule : kv.second) {
            if (rule.runAt != targetRunAt) continue;
            if (!isMainFrame && !rule.allFrames) continue;
            // Skip cosmetic CSS-only injection inside 1x1 hidden tracking subframes (Kiwi optimization)
            if (rule.cssOnly && isHidden1x1Subframe) continue;
            if (isAboutBlank && !rule.matchAboutBlank) continue;

            bool matched = false;
            for (const auto& m : rule.matches) {
                if (KiwiUrlPatternMatcher::MatchesParsedPattern(m, url)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) continue;

            bool excluded = false;
            for (const auto& ex : rule.excludeMatches) {
                if (KiwiUrlPatternMatcher::MatchesParsedPattern(ex, url)) {
                    excluded = true;
                    break;
                }
            }
            if (excluded) continue;

            if (!rule.includeGlobs.empty()) {
                bool gMatch = false;
                for (const auto& g : rule.includeGlobs) {
                    if (KiwiUrlPatternMatcher::MatchesGlob(g, url)) {
                        gMatch = true;
                        break;
                    }
                }
                if (!gMatch) continue;
            }

            bool gExclude = false;
            for (const auto& g : rule.excludeGlobs) {
                if (KiwiUrlPatternMatcher::MatchesGlob(g, url)) {
                    gExclude = true;
                    break;
                }
            }
            if (gExclude) continue;

            out.push_back(rule.extensionId + ":" + rule.scriptId);
        }
    }
    return out;
}

uint64_t KiwiScriptInjectionEngine::GetGeneration() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    return m_generation;
}

size_t KiwiScriptInjectionEngine::RegisteredRuleCount() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    size_t count = 0;
    for (const auto& kv : m_rulesByExtension) count += kv.second.size();
    return count;
}

} // namespace swift::extension
