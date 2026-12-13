#include "kiwi_service_worker_task_queue.h"

#include <chrono>

namespace orion::v8runtime {

KiwiServiceWorkerTaskQueue& KiwiServiceWorkerTaskQueue::GetInstance() {
    static KiwiServiceWorkerTaskQueue* instance = new KiwiServiceWorkerTaskQueue();
    return *instance;
}

uint64_t KiwiServiceWorkerTaskQueue::NowMs() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

void KiwiServiceWorkerTaskQueue::PruneExpiredLocked(ExtensionQueueState& st, uint64_t nowMs) {
    for (auto it = st.keepalives.begin(); it != st.keepalives.end();) {
        if (it->second.expiresAtMs > 0 && nowMs >= it->second.expiresAtMs) {
            it = st.keepalives.erase(it);
        } else {
            ++it;
        }
    }
}

void KiwiServiceWorkerTaskQueue::ActivateExtension(const std::string& extensionId,
                                                   int32_t generationId) {
    if (extensionId.empty() || generationId <= 0) return;
    std::lock_guard<std::mutex> lock(m_mutex);
    auto& st = m_queues[extensionId];
    if (st.activeGeneration != generationId) {
        // Drop tasks & keepalives belonging to an older generation.
        st.highQueue.clear();
        st.normalQueue.clear();
        st.lowQueue.clear();
        st.keepalives.clear();
    }
    st.activeGeneration = generationId;
    st.active = true;
    st.lastActivityMs = NowMs();
}

void KiwiServiceWorkerTaskQueue::DeactivateExtension(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_queues.erase(extensionId);
}

void KiwiServiceWorkerTaskQueue::ClearAll() {
    std::lock_guard<std::mutex> lock(m_mutex);
    m_queues.clear();
}

bool KiwiServiceWorkerTaskQueue::EnqueueTask(const KiwiQueuedWorkerTask& task) {
    if (task.extensionId.empty() || task.eventName.empty()) return false;
    std::lock_guard<std::mutex> lock(m_mutex);
    auto& st = m_queues[task.extensionId];
    const size_t total = st.highQueue.size() + st.normalQueue.size() + st.lowQueue.size();
    if (total >= kMaxPendingPerExtension) {
        // Shed oldest low-priority task before rejecting.
        if (!st.lowQueue.empty()) {
            st.lowQueue.pop_front();
        } else {
            return false;
        }
    }
    KiwiQueuedWorkerTask copy = task;
    copy.enqueuedAtMs = NowMs();
    switch (copy.priority) {
        case KiwiTaskPriority::HIGH:   st.highQueue.push_back(std::move(copy)); break;
        case KiwiTaskPriority::NORMAL: st.normalQueue.push_back(std::move(copy)); break;
        case KiwiTaskPriority::LOW:    st.lowQueue.push_back(std::move(copy)); break;
    }
    st.lastActivityMs = NowMs();
    return true;
}

std::vector<KiwiQueuedWorkerTask> KiwiServiceWorkerTaskQueue::DrainTasksForGeneration(
    const std::string& extensionId,
    int32_t generationId) {
    std::vector<KiwiQueuedWorkerTask> out;
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    if (it == m_queues.end()) return out;
    auto& st = it->second;
    if (generationId > 0 && st.activeGeneration > 0 && st.activeGeneration != generationId) {
        return out;
    }

    auto drainQueue = [&](std::deque<KiwiQueuedWorkerTask>& q) {
        while (!q.empty()) {
            KiwiQueuedWorkerTask t = std::move(q.front());
            q.pop_front();
            if (t.generationId <= 0 || generationId <= 0 || t.generationId == generationId) {
                out.push_back(std::move(t));
            }
        }
    };
    drainQueue(st.highQueue);
    drainQueue(st.normalQueue);
    drainQueue(st.lowQueue);
    if (!out.empty()) {
        st.lastActivityMs = NowMs();
    }
    return out;
}

size_t KiwiServiceWorkerTaskQueue::PendingTaskCount(const std::string& extensionId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    if (it == m_queues.end()) return 0;
    const auto& st = it->second;
    return st.highQueue.size() + st.normalQueue.size() + st.lowQueue.size();
}

bool KiwiServiceWorkerTaskQueue::AddKeepalive(const std::string& extensionId,
                                              int32_t generationId,
                                              const std::string& token,
                                              const std::string& reason,
                                              uint64_t timeoutMs) {
    if (extensionId.empty() || token.empty()) return false;
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    if (it == m_queues.end() || !it->second.active) return false;
    if (generationId > 0 && it->second.activeGeneration != generationId) return false;
    const uint64_t now = NowMs();
    PruneExpiredLocked(it->second, now);
    KiwiKeepaliveEntry entry;
    entry.token = token;
    entry.reason = reason;
    entry.expiresAtMs = timeoutMs > 0 ? (now + timeoutMs) : 0;
    it->second.keepalives[token] = std::move(entry);
    it->second.lastActivityMs = now;
    return true;
}

bool KiwiServiceWorkerTaskQueue::RemoveKeepalive(const std::string& extensionId,
                                                 const std::string& token) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    if (it == m_queues.end()) return false;
    const bool removed = it->second.keepalives.erase(token) > 0;
    if (removed) it->second.lastActivityMs = NowMs();
    return removed;
}

size_t KiwiServiceWorkerTaskQueue::ActiveKeepaliveCount(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    if (it == m_queues.end()) return 0;
    PruneExpiredLocked(it->second, NowMs());
    return it->second.keepalives.size();
}

void KiwiServiceWorkerTaskQueue::PruneExpiredKeepalives(const std::string& extensionId) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    if (it == m_queues.end()) return;
    PruneExpiredLocked(it->second, NowMs());
}

bool KiwiServiceWorkerTaskQueue::IsIdleEligible(const std::string& extensionId,
                                                uint64_t idleThresholdMs) {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    if (it == m_queues.end() || !it->second.active) return true;
    const uint64_t now = NowMs();
    PruneExpiredLocked(it->second, now);
    if (!it->second.keepalives.empty()) return false;
    if (!it->second.highQueue.empty() || !it->second.normalQueue.empty() || !it->second.lowQueue.empty()) {
        return false;
    }
    return now >= it->second.lastActivityMs + idleThresholdMs;
}

uint64_t KiwiServiceWorkerTaskQueue::GetLastActivityMs(const std::string& extensionId) const {
    std::lock_guard<std::mutex> lock(m_mutex);
    auto it = m_queues.find(extensionId);
    return it == m_queues.end() ? 0 : it->second.lastActivityMs;
}

} // namespace orion::v8runtime
