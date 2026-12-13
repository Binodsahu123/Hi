#include "main_world_executor.h"
#include <cctype>
namespace swift::extension {
bool MainWorldExecutor::ValidateJavaScript(const std::string& code) const {
    size_t start = 0;
    while (start < code.size() && std::isspace(static_cast<unsigned char>(code[start]))) {
        ++start;
    }
    if (start >= code.size()) return false;
    constexpr const char* kPrefix = "javascript:";
    constexpr size_t kPrefixLen = 11;
    if (code.size() - start >= kPrefixLen) {
        bool matchesPrefix = true;
        for (size_t i = 0; i < kPrefixLen; ++i) {
            if (std::tolower(static_cast<unsigned char>(code[start + i])) != kPrefix[i]) {
                matchesPrefix = false;
                break;
            }
        }
        if (matchesPrefix) return false;
    }
    return true;
}
}
