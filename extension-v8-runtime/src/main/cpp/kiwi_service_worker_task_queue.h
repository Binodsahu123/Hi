#ifndef KIWI_SERVICE_WORKER_TASK_QUEUE_H
#define KIWI_SERVICE_WORKER_TASK_QUEUE_H

#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace orion::v8runtime {

/**
 * Native C++20 mirror of Chromium/Kiwi's `extensions::ServiceWorkerTaskQueue`.
 *
 * Queues events arriving while a worker is waking/starting, enforces strict
 * generation matching, tracks per-worker keepalive tokens (WAIT_UNTIL,
 * PORT_CONNECTION, MESSAGE_RESPONSE), and evaluates idle-suspension readiness.
 */
enum class KiwiTaskPriority : int32_t {
    HIGH = 0,
    NORMAL = 1,
    LOW = 2
};

struct KiwiQueuedWorkerTask {
    std::string taskId;
    std::string extensionId;
    int32_t generationId = 0;
    std::string eventName;
    std::string payloadJson;
    KiwiTaskPriority priority = KiwiTaskPriority::NORMAL;
    uint64_t enqueuedAtMs = 0;
};

struct KiwiKeepaliveEntry {
    std::string token;
    std::string reason;
    uint64_t expiresAtMs = 0;
};

class KiwiServiceWorkerTaskQueue {
public:
    static constexpr size_t kMaxPendingPerExtension = 256;

    static KiwiServiceWorkerTaskQueue& GetInstance();

    void ActivateExtension(const std::string& extensionId, int32_t generationId);
    void DeactivateExtension(const std::string& extensionId);
    void ClearAll();

    bool EnqueueTask(const KiwiQueuedWorkerTask& task);
    std::vector<KiwiQueuedWorkerTask> DrainTasksForGeneration(const std::string& extensionId,
                                                              int32_t generationId);
    size_t PendingTaskCount(const std::string& extensionId) const;

    bool AddKeepalive(const std::string& extensionId,
                      int32_t generationId,
                      const std::string& token,
                      const std::string& reason,
                      uint64_t timeoutMs);
    bool RemoveKeepalive(const std::string& extensionId, const std::string& token);
    size_t ActiveKeepaliveCount(const std::string& extensionId);
    void PruneExpiredKeepalives(const std::string& extensionId);

    bool IsIdleEligible(const std::string& extensionId, uint64_t idleThresholdMs);
    uint64_t GetLastActivityMs(const std::string& extensionId) const;

private:
    KiwiServiceWorkerTaskQueue() = default;
    ~KiwiServiceWorkerTaskQueue() = default;

    struct ExtensionQueueState {
        int32_t activeGeneration = 0;
        bool active = false;
        uint64_t lastActivityMs = 0;
        std::deque<KiwiQueuedWorkerTask> highQueue;
        std::deque<KiwiQueuedWorkerTask> normalQueue;
        std::deque<KiwiQueuedWorkerTask> lowQueue;
        std::unordered_map<std::string, KiwiKeepaliveEntry> keepalives;
    };

    static uint64_t NowMs();
    static void PruneExpiredLocked(ExtensionQueueState& st, uint64_t nowMs);

    mutable std::mutex m_mutex;
    std::unordered_map<std::string, ExtensionQueueState> m_queues;
};

} // namespace orion::v8runtime

#endif // KIWI_SERVICE_WORKER_TASK_QUEUE_H
