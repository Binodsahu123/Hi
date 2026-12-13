#include "kiwi_extension_service_core.h"
#include "kiwi_dnr_matcher.h"
#include "kiwi_script_injection_engine.h"

#include <sstream>

namespace swift::extension {

KiwiExtensionServiceCore& KiwiExtensionServiceCore::GetInstance() {
    static KiwiExtensionServiceCore* instance = new KiwiExtensionServiceCore();
    return *instance;
}

int32_t KiwiExtensionServiceCore::RegisterOrUpdateExtension(const std::string& extensionId,
                                                            int32_t manifestVersion,
                                                            bool hasServiceWorker,
                                                            bool enabled) {
    if (extensionId.empty()) return 0;
    std::lock_guard<std::mutex> lock(m_mutex);
    auto& st = m_extensions[extensionId];
    if (st.extensionId.empty()) {
        st.extensionId = extensionId;
        st.generationId = 1;
    } else {
        st.generationId += 1;
    }
    st.manifestVersion = manifestVersion;
    st.hasServiceWorker = hasServiceWorker;
    st.enabled = enabled;
    return st.generationId;
}

bool KiwiExtensionServiceCore::DisableExtensionImmediately(const std::string& extensionId) {
    if (extensionId.empty()) return false;
    KiwiScriptInjectionEngine::GetInstance().UnregisterExtensionScripts(extensionId);
    KiwiDnrMatcher::GetInstance().ClearExtensionRules(extensionId);

    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_extensions.find(extensionId);
    if (it == m_extensions.end()) return false;
    it->second.enabled = false;
    it->second.generationId += 1;
    return true;
}

bool KiwiExtensionServiceCore::RemoveExtensionImmediately(const std::string& extensionId) {
    if (extensionId.empty()) return false;
    KiwiScriptInjectionEngine::GetInstance().UnregisterExtensionScripts(extensionId);
    KiwiDnrMatcher::GetInstance().ClearExtensionRules(extensionId);

    std::lock_guard<std::mutex> lock(m_mutex);
    return m_extensions.erase(extensionId) > 0;
}

int32_t KiwiExtensionServiceCore::GetGeneration(const std::string& extensionId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_extensions.find(extensionId);
    return it == m_extensions.end() ? 0 : it->second.generationId;
}

bool KiwiExtensionServiceCore::IsEnabled(const std::string& extensionId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_extensions.find(extensionId);
    return it != m_extensions.end() && it->second.enabled;
}

std::string KiwiExtensionServiceCore::BuildStatusJson() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    std::ostringstream oss;
    oss << "{\"registeredExtensions\":" << m_extensions.size()
        << ",\"scriptRules\":" << KiwiScriptInjectionEngine::GetInstance().RegisteredRuleCount()
        << ",\"scriptGeneration\":" << KiwiScriptInjectionEngine::GetInstance().GetGeneration()
        << ",\"dnrRules\":" << KiwiDnrMatcher::GetInstance().TotalRuleCount()
        << "}";
    return oss.str();
}

} // namespace swift::extension
