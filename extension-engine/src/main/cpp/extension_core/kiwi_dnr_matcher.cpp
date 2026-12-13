#include "kiwi_dnr_matcher.h"

#include <algorithm>
#include <cctype>

namespace swift::extension {

namespace {

std::string ToLowerAscii(std::string s) {
    for (char& ch : s) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    return s;
}

std::string ExtractHost(const std::string& url) {
    size_t pos = url.find("://");
    size_t start = (pos == std::string::npos) ? 0 : (pos + 3);
    size_t end = url.find_first_of("/:?#", start);
    std::string host = (end == std::string::npos) ? url.substr(start) : url.substr(start, end - start);
    size_t at = host.rfind('@');
    if (at != std::string::npos) host = host.substr(at + 1);
    return ToLowerAscii(host);
}

bool HostMatchesAny(const std::string& host, const std::vector<std::string>& domains) {
    if (host.empty()) return false;
    for (const auto& rawDomain : domains) {
        const std::string d = ToLowerAscii(rawDomain);
        if (d.empty()) continue;
        if (host == d) return true;
        if (host.size() > d.size() + 1 &&
            host.compare(host.size() - d.size(), d.size(), d) == 0 &&
            host[host.size() - d.size() - 1] == '.') {
            return true;
        }
    }
    return false;
}

bool IsSeparatorChar(unsigned char c) {
    return !(std::isalnum(c) || c == '_' || c == '-' || c == '.' || c == '%');
}

bool MatchFilterSub(const char* pat, const char* patEnd,
                    const char* str, const char* strEnd) {
    if (pat == patEnd) return true;
    const char* p = pat;
    const char* s = str;
    while (p < patEnd) {
        if (*p == '*') {
            while (p < patEnd && *p == '*') ++p;
            if (p == patEnd) return true;
            for (const char* tryS = s; tryS <= strEnd; ++tryS) {
                if (MatchFilterSub(p, patEnd, tryS, strEnd)) return true;
            }
            return false;
        }
        if (*p == '^') {
            if (s == strEnd || IsSeparatorChar(static_cast<unsigned char>(*s))) {
                if (s < strEnd) ++s;
                ++p;
                continue;
            }
            return false;
        }
        if (s == strEnd || *p != *s) return false;
        ++p;
        ++s;
    }
    return true;
}

int ActionRank(KiwiDnrAction action) {
    switch (action) {
        case KiwiDnrAction::ALLOW_ALL_REQUESTS: return 5;
        case KiwiDnrAction::ALLOW:              return 4;
        case KiwiDnrAction::BLOCK:              return 3;
        case KiwiDnrAction::REDIRECT:           return 2;
        case KiwiDnrAction::UPGRADE_SCHEME:     return 1;
        case KiwiDnrAction::MODIFY_HEADERS:     return 0;
        case KiwiDnrAction::NONE:               return -1;
    }
    return -1;
}

} // namespace

KiwiDnrMatcher& KiwiDnrMatcher::GetInstance() {
    static KiwiDnrMatcher* instance = new KiwiDnrMatcher();
    return *instance;
}

void KiwiDnrMatcher::SetExtensionRules(const std::string& extensionId,
                                       std::vector<KiwiDnrRule> rules) {
    if (extensionId.empty()) return;
    std::lock_guard<std::mutex> lock(m_mutex);
    if (rules.empty()) {
        m_rulesByExtension.erase(extensionId);
    } else {
        m_rulesByExtension[extensionId] = std::move(rules);
    }
}

void KiwiDnrMatcher::ClearExtensionRules(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_rulesByExtension.erase(extensionId);
}

void KiwiDnrMatcher::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_rulesByExtension.clear();
}

bool KiwiDnrMatcher::MatchesUrlFilter(const std::string& rawFilter,
                                      const std::string& rawUrl,
                                      bool caseSensitive) {
    if (rawFilter.empty() || rawFilter == "*") return true;

    std::string filter = caseSensitive ? rawFilter : ToLowerAscii(rawFilter);
    std::string url = caseSensitive ? rawUrl : ToLowerAscii(rawUrl);

    bool anchorDomain = false;
    bool anchorLeft = false;
    bool anchorRight = false;

    if (filter.size() >= 2 && filter[0] == '|' && filter[1] == '|') {
        anchorDomain = true;
        filter.erase(0, 2);
    } else if (!filter.empty() && filter[0] == '|') {
        anchorLeft = true;
        filter.erase(0, 1);
    }

    if (!filter.empty() && filter.back() == '|') {
        anchorRight = true;
        filter.pop_back();
    }

    const char* pat = filter.data();
    const char* patEnd = pat + filter.size();
    const char* uBeg = url.data();
    const char* uEnd = uBeg + url.size();

    auto matchAt = [&](const char* startPos) -> bool {
        if (anchorRight) {
            // Require match to consume until end of URL when right-anchored.
            // Check every suffix boundary or full match against truncated/end.
            std::string anchoredPat(pat, patEnd);
            // Only match when the pattern itself matches all the way to uEnd.
            // Quick exact tail optimization when no * / ^:
            if (anchoredPat.find('*') == std::string::npos &&
                anchoredPat.find('^') == std::string::npos) {
                const size_t avail = static_cast<size_t>(uEnd - startPos);
                if (avail != anchoredPat.size()) return false;
                return std::equal(anchoredPat.begin(), anchoredPat.end(), startPos);
            }
            if (!MatchFilterSub(pat, patEnd, startPos, uEnd)) return false;
            // Verify right anchor holds by testing suffix at exact end if filter ends literally.
            if (!anchoredPat.empty() && anchoredPat.back() != '*' && anchoredPat.back() != '^') {
                return uEnd > uBeg && *(uEnd - 1) == anchoredPat.back();
            }
            return true;
        }
        return MatchFilterSub(pat, patEnd, startPos, uEnd);
    };

    if (anchorLeft) {
        return matchAt(uBeg);
    }

    if (anchorDomain) {
        const size_t schemePos = url.find("://");
        if (schemePos == std::string::npos) return false;
        const size_t hostStart = schemePos + 3;
        const size_t hostEnd = std::min(url.find('/', hostStart), static_cast<size_t>(uEnd - uBeg));
        for (size_t pos = hostStart; pos < hostEnd; ++pos) {
            if (pos == hostStart || url[pos - 1] == '.') {
                if (matchAt(uBeg + pos)) return true;
            }
        }
        return false;
    }

    for (const char* pos = uBeg; pos <= uEnd; ++pos) {
        if (matchAt(pos)) return true;
    }
    return false;
}

KiwiDnrMatchResult KiwiDnrMatcher::EvaluateRequest(const std::string& url,
                                                   const std::string& initiatorHost,
                                                   const std::string& resourceType) const {
    KiwiDnrMatchResult best;
    const std::string normInitHost = ToLowerAscii(initiatorHost);
    const std::string normReqHost = ExtractHost(url);
    const std::string normType = ToLowerAscii(resourceType);

    std::lock_guard<std::mutex> lock(m_mutex);
    for (const auto& kv : m_rulesByExtension) {
        for (const auto& rule : kv.second) {
            if (!rule.resourceTypes.empty() && !normType.empty()) {
                bool typeOk = false;
                for (const auto& rt : rule.resourceTypes) {
                    if (ToLowerAscii(rt) == normType) {
                        typeOk = true;
                        break;
                    }
                }
                if (!typeOk) continue;
            }
            if (!rule.requestDomains.empty() &&
                !HostMatchesAny(normInitHost.empty() ? normReqHost : normInitHost, rule.requestDomains)) {
                continue;
            }
            if (!rule.excludedRequestDomains.empty() &&
                HostMatchesAny(normInitHost.empty() ? normReqHost : normInitHost, rule.excludedRequestDomains)) {
                continue;
            }
            if (!MatchesUrlFilter(rule.urlFilter, url, rule.caseSensitive)) {
                continue;
            }

            if (!best.matched ||
                rule.priority > best.priority ||
                (rule.priority == best.priority && ActionRank(rule.action) > ActionRank(best.action))) {
                best.matched = true;
                best.ruleId = rule.id;
                best.priority = rule.priority;
                best.extensionId = rule.extensionId;
                best.action = rule.action;
                best.redirectUrl = rule.redirectUrl;
            }
        }
    }
    return best;
}

size_t KiwiDnrMatcher::TotalRuleCount() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    size_t count = 0;
    for (const auto& kv : m_rulesByExtension) count += kv.second.size();
    return count;
}

} // namespace swift::extension
