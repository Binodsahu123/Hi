#include "kiwi_url_pattern_matcher.h"

#include <algorithm>
#include <cctype>

namespace swift::extension {

namespace {

std::string ToLowerAscii(std::string s) {
    for (char& ch : s) {
        ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    }
    return s;
}

std::string TrimAscii(const std::string& s) {
    size_t start = 0;
    while (start < s.size() && std::isspace(static_cast<unsigned char>(s[start]))) ++start;
    size_t end = s.size();
    while (end > start && std::isspace(static_cast<unsigned char>(s[end - 1]))) --end;
    return s.substr(start, end - start);
}

struct DecomposedUrl {
    bool valid = false;
    std::string scheme;
    std::string host;
    std::string pathAndQuery;
};

DecomposedUrl DecomposeUrl(const std::string& rawUrl) {
    DecomposedUrl out;
    const std::string trimmed = TrimAscii(rawUrl);
    const size_t schemePos = trimmed.find("://");
    if (schemePos == std::string::npos || schemePos == 0) {
        return out;
    }
    out.scheme = ToLowerAscii(trimmed.substr(0, schemePos));
    const size_t restStart = schemePos + 3;
    if (out.scheme == "file") {
        out.host.clear();
        size_t slash = trimmed.find('/', restStart);
        out.pathAndQuery = (slash == std::string::npos) ? "/" : trimmed.substr(slash);
        out.valid = true;
        return out;
    }

    size_t pathStart = trimmed.find_first_of("/?#", restStart);
    std::string authority = (pathStart == std::string::npos)
                                ? trimmed.substr(restStart)
                                : trimmed.substr(restStart, pathStart - restStart);

    // Strip userinfo if present (user:pass@host)
    size_t atPos = authority.rfind('@');
    if (atPos != std::string::npos) {
        authority = authority.substr(atPos + 1);
    }

    // Handle IPv6 brackets or strip :port
    if (!authority.empty() && authority.front() == '[') {
        size_t closeBracket = authority.find(']');
        out.host = ToLowerAscii(closeBracket == std::string::npos ? authority : authority.substr(0, closeBracket + 1));
    } else {
        size_t colonPos = authority.find(':');
        out.host = ToLowerAscii(colonPos == std::string::npos ? authority : authority.substr(0, colonPos));
    }

    if (pathStart == std::string::npos || trimmed[pathStart] != '/') {
        out.pathAndQuery = "/";
        if (pathStart != std::string::npos) {
            out.pathAndQuery += trimmed.substr(pathStart);
        }
    } else {
        // Strip fragment #... for matching, preserve query
        size_t hashPos = trimmed.find('#', pathStart);
        out.pathAndQuery = (hashPos == std::string::npos)
                               ? trimmed.substr(pathStart)
                               : trimmed.substr(pathStart, hashPos - pathStart);
    }
    out.valid = true;
    return out;
}

bool WildcardMatchImpl(const char* pat, const char* str, bool supportQuestion) {
    const char* star = nullptr;
    const char* ss = str;
    while (*str) {
        if (*pat == '*') {
            star = pat++;
            ss = str;
        } else if ((supportQuestion && *pat == '?') || (*pat == *str)) {
            ++pat;
            ++str;
        } else if (star) {
            pat = star + 1;
            str = ++ss;
        } else {
            return false;
        }
    }
    while (*pat == '*') ++pat;
    return *pat == '\0';
}

} // namespace

KiwiParsedUrlPattern KiwiUrlPatternMatcher::ParseMatchPattern(const std::string& raw) {
    KiwiParsedUrlPattern parsed;
    const std::string p = TrimAscii(raw);
    if (p.empty()) return parsed;

    if (p == "<all_urls>") {
        parsed.valid = true;
        parsed.matchAllUrls = true;
        return parsed;
    }

    const size_t schemePos = p.find("://");
    if (schemePos == std::string::npos || schemePos == 0) {
        return parsed;
    }

    const std::string scheme = ToLowerAscii(p.substr(0, schemePos));
    if (scheme == "*") {
        parsed.schemeAny = true;
    } else if (scheme == "http" || scheme == "https" || scheme == "file" ||
               scheme == "ftp" || scheme == "ws" || scheme == "wss" ||
               scheme == "chrome-extension" || scheme == "swift-extension") {
        parsed.scheme = scheme;
    } else {
        return parsed;
    }

    const size_t restStart = schemePos + 3;
    const size_t pathPos = p.find('/', restStart);
    if (pathPos == std::string::npos) {
        return parsed;
    }

    std::string host = ToLowerAscii(p.substr(restStart, pathPos - restStart));
    // Strip optional port matcher from pattern host if any
    if (!host.empty() && host.front() != '[') {
        size_t colonPos = host.find(':');
        if (colonPos != std::string::npos) {
            host = host.substr(0, colonPos);
        }
    }

    if (scheme == "file") {
        parsed.hostAny = true;
    } else if (host == "*") {
        parsed.hostAny = true;
    } else if (host.rfind("*.", 0) == 0 && host.size() > 2) {
        parsed.hostMatchSubdomains = true;
        parsed.host = host.substr(2);
    } else if (!host.empty()) {
        if (host.find('*') != std::string::npos) {
            return parsed; // Invalid host wildcard per Chromium URLPattern spec
        }
        parsed.host = host;
    } else {
        return parsed;
    }

    parsed.pathPattern = p.substr(pathPos);
    if (parsed.pathPattern.empty()) parsed.pathPattern = "/";
    parsed.valid = true;
    return parsed;
}

bool KiwiUrlPatternMatcher::MatchesParsedPattern(const KiwiParsedUrlPattern& parsed,
                                                 const std::string& url) {
    if (!parsed.valid) return false;
    const DecomposedUrl d = DecomposeUrl(url);
    if (!d.valid) return false;

    if (parsed.matchAllUrls) {
        return d.scheme == "http" || d.scheme == "https" || d.scheme == "file" ||
               d.scheme == "ftp" || d.scheme == "ws" || d.scheme == "wss";
    }

    if (parsed.schemeAny) {
        if (d.scheme != "http" && d.scheme != "https" && d.scheme != "ws" && d.scheme != "wss") {
            return false;
        }
    } else if (d.scheme != parsed.scheme) {
        return false;
    }

    if (!parsed.hostAny) {
        if (parsed.hostMatchSubdomains) {
            if (d.host != parsed.host) {
                const size_t subLen = d.host.size();
                const size_t baseLen = parsed.host.size();
                if (subLen <= baseLen + 1) return false;
                if (d.host.compare(subLen - baseLen, baseLen, parsed.host) != 0) return false;
                if (d.host[subLen - baseLen - 1] != '.') return false;
            }
        } else if (d.host != parsed.host) {
            return false;
        }
    }

    if (parsed.pathPattern == "/*") {
        return true;
    }
    return WildcardMatchImpl(parsed.pathPattern.c_str(), d.pathAndQuery.c_str(), false);
}

bool KiwiUrlPatternMatcher::MatchesPattern(const std::string& pattern, const std::string& url) {
    return MatchesParsedPattern(ParseMatchPattern(pattern), url);
}

bool KiwiUrlPatternMatcher::MatchesGlob(const std::string& globPattern, const std::string& target) {
    return WildcardMatchImpl(globPattern.c_str(), target.c_str(), true);
}

bool KiwiUrlPatternMatcher::MatchesUrlSet(const std::vector<std::string>& matches,
                                          const std::vector<std::string>& excludeMatches,
                                          const std::vector<std::string>& includeGlobs,
                                          const std::vector<std::string>& excludeGlobs,
                                          const std::string& url) {
    if (matches.empty()) return false;
    bool included = false;
    for (const auto& m : matches) {
        if (MatchesPattern(m, url)) {
            included = true;
            break;
        }
    }
    if (!included) return false;

    for (const auto& ex : excludeMatches) {
        if (MatchesPattern(ex, url)) return false;
    }

    if (!includeGlobs.empty()) {
        bool globMatched = false;
        for (const auto& g : includeGlobs) {
            if (MatchesGlob(g, url)) {
                globMatched = true;
                break;
            }
        }
        if (!globMatched) return false;
    }

    for (const auto& g : excludeGlobs) {
        if (MatchesGlob(g, url)) return false;
    }

    return true;
}

} // namespace swift::extension
