#include "kiwi_extension_registry.h"

#include <chrono>
#include <sstream>

namespace orion::v8runtime {

KiwiExtensionRegistry& KiwiExtensionRegistry::GetInstance() {
    static KiwiExtensionRegistry* instance = new KiwiExtensionRegistry();
    return *instance;
}

uint64_t KiwiExtensionRegistry::NowEpochMs() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

const char* KiwiExtensionRegistry::StateName(KiwiWorkerLifecycleState state) {
    switch (state) {
        case KiwiWorkerLifecycleState::DORMANT:     return "DORMANT";
        case KiwiWorkerLifecycleState::STARTING:    return "STARTING";
        case KiwiWorkerLifecycleState::RUNNING:     return "RUNNING";
        case KiwiWorkerLifecycleState::STOPPING:    return "STOPPING";
        case KiwiWorkerLifecycleState::DISABLED:    return "DISABLED";
        case KiwiWorkerLifecycleState::CRASHED:     return "CRASHED";
        case KiwiWorkerLifecycleState::QUARANTINED: return "QUARANTINED";
    }
    return "UNKNOWN";
}

void KiwiExtensionRegistry::RegisterOrUpdate(const std::string& extensionId,
                                             const std::string& rootPath,
                                             const std::string& scriptPath,
                                             bool isModule,
                                             int32_t generationId,
                                             int32_t heapLimitMb) {
    if (extensionId.empty()) return;
    const uint64_t now = NowEpochMs();
    std::lock_guard<std::mutex> lock(m_mutex);
    auto& rec = m_records[extensionId];
    rec.extensionId = extensionId;
    rec.rootPath = rootPath;
    rec.scriptPath = scriptPath;
    rec.isModule = isModule;
    rec.generationId = generationId;
    rec.heapLimitMb = heapLimitMb;
    rec.state = KiwiWorkerLifecycleState::STARTING;
    rec.lastStateChangeMs = now;
    rec.lastActivityMs = now;
    rec.lastError.clear();
}

bool KiwiExtensionRegistry::TransitionState(const std::string& extensionId,
                                            int32_t generationId,
                                            KiwiWorkerLifecycleState newState,
                                            const std::string& errorDetail) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it == m_records.end()) return false;
    if (generationId > 0 && it->second.generationId != generationId) return false;
    const uint64_t now = NowEpochMs();
    it->second.state = newState;
    it->second.lastStateChangeMs = now;
    it->second.lastActivityMs = now;
    if (newState == KiwiWorkerLifecycleState::RUNNING) {
        it->second.consecutiveCrashCount = 0;
        it->second.lastError.clear();
    } else if (newState == KiwiWorkerLifecycleState::CRASHED) {
        it->second.consecutiveCrashCount += 1;
        if (!errorDetail.empty()) it->second.lastError = errorDetail;
        if (it->second.consecutiveCrashCount >= 3) {
            it->second.state = KiwiWorkerLifecycleState::QUARANTINED;
        }
    } else if (!errorDetail.empty()) {
        it->second.lastError = errorDetail;
    }
    return true;
}

void KiwiExtensionRegistry::RecordEventResult(const std::string& extensionId,
                                              int32_t generationId,
                                              bool success) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it == m_records.end()) return;
    if (generationId > 0 && it->second.generationId != generationId) return;
    it->second.eventsDispatched += 1;
    if (!success) it->second.eventsFailed += 1;
    it->second.lastActivityMs = NowEpochMs();
}

void KiwiExtensionRegistry::RecordDiskStream(const std::string& extensionId, uint64_t bytesRead) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it == m_records.end()) return;
    it->second.diskBytesStreamed += bytesRead;
    it->second.lastActivityMs = NowEpochMs();
}

void KiwiExtensionRegistry::UpdateHeapSample(const std::string& extensionId, uint64_t heapBytes) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it == m_records.end()) return;
    it->second.lastHeapBytes = heapBytes;
}

void KiwiExtensionRegistry::TouchActivity(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it != m_records.end()) {
        it->second.lastActivityMs = NowEpochMs();
    }
}

bool KiwiExtensionRegistry::MarkDisabled(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it == m_records.end()) return false;
    it->second.state = KiwiWorkerLifecycleState::DISABLED;
    it->second.lastStateChangeMs = NowEpochMs();
    return true;
}

bool KiwiExtensionRegistry::RemoveExtension(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    return m_records.erase(extensionId) > 0;
}

void KiwiExtensionRegistry::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_records.clear();
}

std::optional<KiwiExtensionRecord> KiwiExtensionRegistry::GetRecord(const std::string& extensionId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it == m_records.end()) return std::nullopt;
    return it->second;
}

std::vector<KiwiExtensionRecord> KiwiExtensionRegistry::SnapshotAll() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    std::vector<KiwiExtensionRecord> out;
    out.reserve(m_records.size());
    for (const auto& kv : m_records) {
        out.push_back(kv.second);
    }
    return out;
}

bool KiwiExtensionRegistry::IsGenerationActive(const std::string& extensionId, int32_t generationId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_records.find(extensionId);
    if (it == m_records.end()) return false;
    if (it->second.state == KiwiWorkerLifecycleState::DISABLED ||
        it->second.state == KiwiWorkerLifecycleState::STOPPING ||
        it->second.state == KiwiWorkerLifecycleState::QUARANTINED) {
        return false;
    }
    return generationId <= 0 || it->second.generationId == generationId;
}

std::string KiwiExtensionRegistry::EscapeJson(const std::string& raw) {
    std::string out;
    out.reserve(raw.size() + 8);
    for (char c : raw) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (static_cast<unsigned char>(c) >= 0x20) out.push_back(c);
                break;
        }
    }
    return out;
}

std::string KiwiExtensionRegistry::BuildDiagnosticsJson() const {
    auto records = SnapshotAll();
    std::ostringstream oss;
    oss << "{\"extensionCount\":" << records.size() << ",\"extensions\":[";
    for (size_t i = 0; i < records.size(); ++i) {
        const auto& r = records[i];
        if (i > 0) oss << ",";
        oss << "{\"id\":\"" << EscapeJson(r.extensionId)
            << "\",\"generation\":" << r.generationId
            << ",\"state\":\"" << StateName(r.state)
            << "\",\"isModule\":" << (r.isModule ? "true" : "false")
            << ",\"heapLimitMb\":" << r.heapLimitMb
            << ",\"heapBytes\":" << r.lastHeapBytes
            << ",\"eventsDispatched\":" << r.eventsDispatched
            << ",\"eventsFailed\":" << r.eventsFailed
            << ",\"diskBytesStreamed\":" << r.diskBytesStreamed
            << ",\"crashes\":" << r.consecutiveCrashCount
            << ",\"lastError\":\"" << EscapeJson(r.lastError) << "\"}";
    }
    oss << "]}";
    return oss.str();
}

} // namespace orion::v8runtime
