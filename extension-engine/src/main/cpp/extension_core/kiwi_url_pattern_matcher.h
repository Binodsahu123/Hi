#ifndef KIWI_URL_PATTERN_MATCHER_H
#define KIWI_URL_PATTERN_MATCHER_H

#include <string>
#include <vector>

namespace swift::extension {

/**
 * Native C++17 mirror of Chromium/Kiwi's `URLPattern` (`extensions/common/url_pattern.cc`).
 *
 * Parses Chromium WebExtension match patterns:
 *   - `<all_urls>`
 *   - `<scheme>://<host><path>` with scheme wildcards (`*`, `http`, `https`, `file`, `ftp`, `ws`, `wss`),
 *     host wildcards (`*`, `*.example.com`, `example.com`), and path globs (`/foo*bar`).
 * Also supports Chromium glob patterns (`*` and `?`) for `include_globs` / `exclude_globs`.
 */
struct KiwiParsedUrlPattern {
    bool valid = false;
    bool matchAllUrls = false;
    bool schemeAny = false;          // `*` matches http & https (and ws/wss)
    std::string scheme;              // lowercase scheme when not schemeAny
    bool hostAny = false;            // `*` matches any host
    bool hostMatchSubdomains = false;// `*.domain`
    std::string host;                // lowercase domain
    std::string pathPattern;         // glob pattern starting with '/'
};

class KiwiUrlPatternMatcher {
public:
    static KiwiParsedUrlPattern ParseMatchPattern(const std::string& pattern);
    static bool MatchesParsedPattern(const KiwiParsedUrlPattern& parsed, const std::string& url);
    static bool MatchesPattern(const std::string& pattern, const std::string& url);
    static bool MatchesGlob(const std::string& globPattern, const std::string& target);

    static bool MatchesUrlSet(const std::vector<std::string>& matches,
                              const std::vector<std::string>& excludeMatches,
                              const std::vector<std::string>& includeGlobs,
                              const std::vector<std::string>& excludeGlobs,
                              const std::string& url);
};

} // namespace swift::extension

#endif // KIWI_URL_PATTERN_MATCHER_H
