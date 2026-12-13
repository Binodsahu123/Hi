#ifndef KIWI_EXTENSION_REGISTRY_H
#define KIWI_EXTENSION_REGISTRY_H

#include <cstdint>
#include <mutex>
#include <optional>
#include <string>
#include <unordered_map>
#include <vector>

namespace orion::v8runtime {

/**
 * Native C++ mirror of Chromium/Kiwi's `extensions::ExtensionRegistry` inside
 * the isolated `:v8worker` OS extension host process.
 *
 * Tracks per-extension lifecycle state, generation numbers, disk install root,
 * memory/event telemetry, and crash quarantine counters without JVM overhead.
 */
enum class KiwiWorkerLifecycleState : int32_t {
    DORMANT = 0,
    STARTING = 1,
    RUNNING = 2,
    STOPPING = 3,
    DISABLED = 4,
    CRASHED = 5,
    QUARANTINED = 6
};

struct KiwiExtensionRecord {
    std::string extensionId;
    std::string rootPath;
    std::string scriptPath;
    bool isModule = false;
    int32_t generationId = 0;
    int32_t heapLimitMb = 128;
    KiwiWorkerLifecycleState state = KiwiWorkerLifecycleState::DORMANT;
    uint64_t lastStateChangeMs = 0;
    uint64_t lastActivityMs = 0;
    uint64_t lastHeapBytes = 0;
    uint64_t eventsDispatched = 0;
    uint64_t eventsFailed = 0;
    uint64_t diskBytesStreamed = 0;
    int32_t consecutiveCrashCount = 0;
    std::string lastError;
};

class KiwiExtensionRegistry {
public:
    static KiwiExtensionRegistry& GetInstance();

    void RegisterOrUpdate(const std::string& extensionId,
                          const std::string& rootPath,
                          const std::string& scriptPath,
                          bool isModule,
                          int32_t generationId,
                          int32_t heapLimitMb);

    bool TransitionState(const std::string& extensionId,
                         int32_t generationId,
                         KiwiWorkerLifecycleState newState,
                         const std::string& errorDetail = "");

    void RecordEventResult(const std::string& extensionId, int32_t generationId, bool success);
    void RecordDiskStream(const std::string& extensionId, uint64_t bytesRead);
    void UpdateHeapSample(const std::string& extensionId, uint64_t heapBytes);
    void TouchActivity(const std::string& extensionId);

    bool MarkDisabled(const std::string& extensionId);
    bool RemoveExtension(const std::string& extensionId);
    void ClearAll();

    std::optional<KiwiExtensionRecord> GetRecord(const std::string& extensionId) const;
    std::vector<KiwiExtensionRecord> SnapshotAll() const;
    bool IsGenerationActive(const std::string& extensionId, int32_t generationId) const;
    std::string BuildDiagnosticsJson() const;

    static const char* StateName(KiwiWorkerLifecycleState state);
    static uint64_t NowEpochMs();

private:
    KiwiExtensionRegistry() = default;
    ~KiwiExtensionRegistry() = default;

    static std::string EscapeJson(const std::string& raw);

    mutable std::mutex m_mutex;
    std::unordered_map<std::string, KiwiExtensionRecord> m_records;
};

} // namespace orion::v8runtime

#endif // KIWI_EXTENSION_REGISTRY_H
