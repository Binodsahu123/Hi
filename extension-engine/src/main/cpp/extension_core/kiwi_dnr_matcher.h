#ifndef KIWI_DNR_MATCHER_H
#define KIWI_DNR_MATCHER_H

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace swift::extension {

/**
 * Native C++17 DeclarativeNetRequest / AdBlock URL filter matcher.
 * Implements Chromium urlFilter semantics (`||domain^`, `|prefix`, `suffix|`, `^` separator)
 * and domain inclusion/exclusion with instant per-extension disable purge.
 */
enum class KiwiDnrAction : int32_t {
    NONE = 0,
    ALLOW = 1,
    ALLOW_ALL_REQUESTS = 2,
    BLOCK = 3,
    UPGRADE_SCHEME = 4,
    REDIRECT = 5,
    MODIFY_HEADERS = 6
};

struct KiwiDnrRule {
    int32_t id = 0;
    int32_t priority = 1;
    std::string extensionId;
    KiwiDnrAction action = KiwiDnrAction::BLOCK;
    std::string urlFilter;
    std::string redirectUrl;
    std::vector<std::string> requestDomains;
    std::vector<std::string> excludedRequestDomains;
    std::vector<std::string> resourceTypes;
    bool caseSensitive = false;
};

struct KiwiDnrMatchResult {
    bool matched = false;
    int32_t ruleId = 0;
    int32_t priority = 0;
    std::string extensionId;
    KiwiDnrAction action = KiwiDnrAction::NONE;
    std::string redirectUrl;
};

class KiwiDnrMatcher {
public:
    static KiwiDnrMatcher& GetInstance();

    void SetExtensionRules(const std::string& extensionId, std::vector<KiwiDnrRule> rules);
    void ClearExtensionRules(const std::string& extensionId);
    void ClearAll();

    KiwiDnrMatchResult EvaluateRequest(const std::string& url,
                                       const std::string& initiatorHost,
                                       const std::string& resourceType) const;

    size_t TotalRuleCount() const;

    static bool MatchesUrlFilter(const std::string& filter,
                                 const std::string& url,
                                 bool caseSensitive);

private:
    KiwiDnrMatcher() = default;
    ~KiwiDnrMatcher() = default;

    mutable std::mutex m_mutex;
    std::unordered_map<std::string, std::vector<KiwiDnrRule>> m_rulesByExtension;
};

} // namespace swift::extension

#endif // KIWI_DNR_MATCHER_H
