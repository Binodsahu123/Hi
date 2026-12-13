#include "v8_isolate_manager.h"
#include "v8_runtime.h"
#include "v8_jni.h"
#include "kiwi_extension_registry.h"
#include "kiwi_message_router.h"
#include "kiwi_process_manager.h"
#include "kiwi_service_worker_task_queue.h"
#include "kiwi_url_loader_factory.h"
#include <algorithm>
#include <cstdint>
#include <vector>

namespace orion::v8runtime {

V8IsolateManager& V8IsolateManager::GetInstance() {
    // Intentionally heap-allocate the process singleton. JNI_OnUnload performs the explicit
    // native shutdown before V8::Dispose/DisposePlatform; a C++ static destructor could otherwise
    // run after V8 has already been disposed and touch dead isolate state.
    static V8IsolateManager* instance = new V8IsolateManager();
    return *instance;
}

V8IsolateManager::~V8IsolateManager() = default;

std::shared_ptr<WorkerInstance> V8IsolateManager::FindWorker(const std::string& extensionId, int generationId) {
    std::lock_guard<std::mutex> lock(m_registryMutex);
    auto it = m_workers.find(extensionId);
    if (it == m_workers.end()) return nullptr;
    if (generationId > 0 && it->second->generationId != generationId) return nullptr;
    if (it->second->disposed.load(std::memory_order_acquire)) return nullptr;
    return it->second;
}

void V8IsolateManager::DisposeWorkerInstance(const std::shared_ptr<WorkerInstance>& instance) {
    if (!instance) return;

#if ORION_HAS_V8
    // Signal termination cleanly without acquiring workerMutex or v8::Locker so any runaway JS loop unwinds promptly.
    {
        std::lock_guard<std::mutex> isoLock(instance->isolatePtrMutex);
        if (instance->isolate && !instance->disposed.load(std::memory_order_acquire)) {
            instance->isolate->TerminateExecution();
        }
    }
#endif

    std::lock_guard<std::recursive_mutex> workerLock(instance->workerMutex);
    if (instance->disposed.exchange(true, std::memory_order_acq_rel)) {
        return;
    }

#if ORION_HAS_V8
    v8::Isolate* isolateToDispose = nullptr;
    {
        std::lock_guard<std::mutex> isoLock(instance->isolatePtrMutex);
        isolateToDispose = instance->isolate;
    }
    if (isolateToDispose) {
        {
            v8::Locker locker(isolateToDispose);
            v8::Isolate::Scope isolate_scope(isolateToDispose);
            // Cancel any pending TerminateExecution BEFORE tearing down V8 contexts so
            // ~V8ExtensionContext() never re-enters V8 scopes while termination is active.
            isolateToDispose->CancelTerminateExecution();
            {
                v8::HandleScope handle_scope(isolateToDispose);
                instance->context.reset();
            }
            // Drain pending foreground platform tasks & microtasks BEFORE Dispose()
            // to avoid use-after-free crashes inside libNativeScript V8 platform queues.
            isolateToDispose->CancelTerminateExecution();
            isolateToDispose->PerformMicrotaskCheckpoint();
            V8EngineRuntime::PumpMessageLoop(isolateToDispose);
            isolateToDispose->LowMemoryNotification();
            V8EngineRuntime::PumpMessageLoop(isolateToDispose);
        }
        {
            std::lock_guard<std::mutex> isoLock(instance->isolatePtrMutex);
            instance->isolate = nullptr;
        }
        isolateToDispose->Dispose();
    }
    if (instance->allocator) {
        delete instance->allocator;
        instance->allocator = nullptr;
    }
#else
    instance->context.reset();
    std::lock_guard<std::mutex> isoLock(instance->isolatePtrMutex);
    instance->isolate = nullptr;
#endif
}

bool V8IsolateManager::CreateWorker(const std::string& extensionId,
                                    int generationId,
                                    const std::string& scriptPath,
                                    const std::string& bootstrapScript,
                                    bool isModule,
                                    const std::string& moduleSourcesBlob,
                                    const std::string& extensionRootPath,
                                    int maxHeapMemoryMb) {
    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: native worker creation | Status: START | Extension: %s | Generation: %d | ScriptPath: %s | IsModule: %d",
                         extensionId.c_str(), generationId, scriptPath.c_str(), isModule ? 1 : 0);

#if ORION_HAS_V8
    // Global V8 initialization belongs to V8Runtime/NativeV8RuntimeCoordinator.
    // This execution primitive must never implicitly initialize the global engine.
    if (!V8EngineRuntime::IsInitialized()) {
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: native worker creation | Status: ERROR | Extension: %s | Generation: %d | Reason: V8 runtime is not READY",
                             extensionId.c_str(), generationId);
        LOGE("Failed to create V8 worker for %s: V8 runtime is not READY (%s)",
             extensionId.c_str(), V8EngineRuntime::GetFailureReason().c_str());
        DispatchWorkerStarted(extensionId, generationId, false);
        return false;
    }

    std::shared_ptr<WorkerInstance> previousToDispose;
    {
        std::lock_guard<std::mutex> regLock(m_registryMutex);
        auto existing = m_workers.find(extensionId);
        if (existing != m_workers.end()) {
            if (!existing->second->disposed.load(std::memory_order_acquire) &&
                existing->second->generationId == generationId &&
                existing->second->context &&
                existing->second->isolate) {
                LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: native worker creation | Status: SUCCESS | Extension: %s | Generation: %d | ReusedExisting",
                                     extensionId.c_str(), generationId);
                LOGI("Reusing existing V8 isolate for extension %s (gen %d)", extensionId.c_str(), generationId);
                DispatchWorkerStarted(extensionId, generationId, true);
                return true;
            }
            previousToDispose = existing->second;
            m_workers.erase(existing);
        }
    }

    if (previousToDispose) {
        DisposeWorkerInstance(previousToDispose);
        previousToDispose.reset();
    }

    auto instance = std::make_shared<WorkerInstance>();
    instance->extensionId = extensionId;
    instance->generationId = generationId;

    const int32_t boundedHeapMiB = KiwiProcessManager::GetInstance().ResolveAdaptiveHeapLimitMb(maxHeapMemoryMb);
    KiwiUrlLoaderFactory::GetInstance().RegisterExtensionRoot(extensionId, extensionRootPath);
    KiwiExtensionRegistry::GetInstance().RegisterOrUpdate(
        extensionId, extensionRootPath, scriptPath, isModule, generationId, boundedHeapMiB);
    ScopedKiwiExecutionGuard createGuard(extensionId, generationId, "CreateWorker", 45000ULL);

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: V8 isolate creation | Status: START | Extension: %s | Generation: %d | HeapLimitMb: %d",
                         extensionId.c_str(), generationId, boundedHeapMiB);
    instance->allocator = v8::ArrayBuffer::Allocator::NewDefaultAllocator();
    if (!instance->allocator) {
        LOGE("ArrayBuffer allocator allocation failed for %s", extensionId.c_str());
        KiwiExtensionRegistry::GetInstance().TransitionState(
            extensionId, generationId, KiwiWorkerLifecycleState::CRASHED, "Allocator allocation failed");
        DispatchWorkerStarted(extensionId, generationId, false);
        return false;
    }

    v8::Isolate::CreateParams params;
    params.array_buffer_allocator = instance->allocator;
    const std::uint64_t heapBytes = static_cast<std::uint64_t>(boundedHeapMiB) * 1024ULL * 1024ULL;
    params.constraints.ConfigureDefaultsFromHeapSize(
        8ULL * 1024ULL * 1024ULL,
        heapBytes);
    instance->isolate = v8::Isolate::New(params);

    if (!instance->isolate) {
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: V8 isolate creation | Status: ERROR | Extension: %s | Generation: %d | Reason: v8::Isolate::New returned null",
                             extensionId.c_str(), generationId);
        delete instance->allocator;
        instance->allocator = nullptr;
        KiwiExtensionRegistry::GetInstance().TransitionState(
            extensionId, generationId, KiwiWorkerLifecycleState::CRASHED, "v8::Isolate::New returned null");
        DispatchWorkerStarted(extensionId, generationId, false);
        return false;
    }

    instance->isolate->SetFatalErrorHandler([](const char* location, const char* message) {
        LOGE("[OrionV8] Isolate fatal error at %s: %s",
             location ? location : "<unknown>",
             message ? message : "<none>");
    });
    instance->isolate->SetOOMErrorHandler([](const char* location, const v8::OOMDetails& details) {
        LOGE("[OrionV8] Isolate OOM at %s (is_heap_oom=%d, detail=%s)",
             location ? location : "<unknown>",
             details.is_heap_oom ? 1 : 0,
             details.detail ? details.detail : "<none>");
    });
    instance->isolate->AddNearHeapLimitCallback(
        [](void* data, size_t current_heap_limit, size_t initial_heap_limit) -> size_t {
            auto* iso = static_cast<v8::Isolate*>(data);
            constexpr size_t kGraceBytes = 32ULL * 1024ULL * 1024ULL;
            if (current_heap_limit < initial_heap_limit + kGraceBytes) {
                LOGW("[OrionV8] Isolate approaching heap limit (%zu bytes); granting +32 MiB temporary burst headroom",
                     current_heap_limit);
                return current_heap_limit + kGraceBytes;
            }
            LOGE("[OrionV8] Isolate exceeded heap limit even after burst headroom (%zu bytes); terminating runaway worker execution",
                 current_heap_limit);
            if (iso) {
                iso->TerminateExecution();
            }
            // Grant temporary 16 MiB emergency headroom so V8 can unwind TerminateExecution safely.
            return current_heap_limit + (16ULL * 1024ULL * 1024ULL);
        },
        instance->isolate
    );
    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: V8 isolate creation | Status: SUCCESS | Extension: %s | Generation: %d",
                         extensionId.c_str(), generationId);

    instance->context = std::make_unique<V8ExtensionContext>(extensionId, generationId, isModule);
    if (!instance->context->Initialize(instance->isolate, scriptPath, bootstrapScript, moduleSourcesBlob, extensionRootPath)) {
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: native worker creation | Status: ERROR | Extension: %s | Generation: %d | Reason: V8ExtensionContext::Initialize failed",
                             extensionId.c_str(), generationId);
        KiwiExtensionRegistry::GetInstance().TransitionState(
            extensionId, generationId, KiwiWorkerLifecycleState::CRASHED, "V8ExtensionContext::Initialize failed");
        DisposeWorkerInstance(instance);
        DispatchWorkerStarted(extensionId, generationId, false);
        return false;
    }

    std::shared_ptr<WorkerInstance> racedExisting;
    {
        std::lock_guard<std::mutex> regLock(m_registryMutex);
        auto it = m_workers.find(extensionId);
        if (it != m_workers.end()) {
            racedExisting = it->second;
        }
        m_workers[extensionId] = instance;
    }
    if (racedExisting) {
        DisposeWorkerInstance(racedExisting);
    }

    KiwiServiceWorkerTaskQueue::GetInstance().ActivateExtension(extensionId, generationId);
    KiwiExtensionRegistry::GetInstance().TransitionState(
        extensionId, generationId, KiwiWorkerLifecycleState::RUNNING);

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: native worker creation | Status: SUCCESS | Extension: %s | Generation: %d",
                         extensionId.c_str(), generationId);
    LOGI("Created real V8 isolate and worker instance for extension %s (gen %d, heap=%d MiB)",
         extensionId.c_str(), generationId, boundedHeapMiB);
    DispatchWorkerStarted(extensionId, generationId, true);
    return true;
#else
    LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: native worker creation | Status: ERROR | Extension: %s | Generation: %d | Reason: ORION_HAS_V8 is false",
                         extensionId.c_str(), generationId);
    LOGI("V8 Isolate creation requested for %s, pending external V8 NDK library build.", extensionId.c_str());
    DispatchWorkerStarted(extensionId, generationId, false);
    return false;
#endif
}

bool V8IsolateManager::ExecuteScript(const std::string& extensionId, int generationId, const std::string& scriptContent) {
    return ExecuteScriptWithResult(extensionId, generationId, scriptContent, nullptr);
}

bool V8IsolateManager::ExecuteScriptFile(const std::string& extensionId, int generationId, const std::string& relativePath) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) return false;
    ScopedKiwiExecutionGuard guard(extensionId, worker->generationId, "ExecuteScriptFile", 35000ULL);
    std::lock_guard<std::recursive_mutex> lock(worker->workerMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->context) return false;
    return worker->context->ExecuteScriptFile(relativePath);
}

bool V8IsolateManager::ExecuteScriptWithResult(const std::string& extensionId, int generationId, const std::string& scriptContent, std::string* resultJson) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) return false;
    ScopedKiwiExecutionGuard guard(extensionId, worker->generationId, "ExecuteScript", 30000ULL);
    std::lock_guard<std::recursive_mutex> lock(worker->workerMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->context) return false;
    return worker->context->ExecuteScriptWithResult(scriptContent, resultJson);
}

bool V8IsolateManager::DispatchEvent(const std::string& extensionId, int generationId, const std::string& eventName, const std::string& payloadJson) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) {
        DispatchEventHandled(extensionId, generationId, eventName, false);
        return false;
    }
    ScopedKiwiExecutionGuard guard(extensionId, worker->generationId, "DispatchEvent", 15000ULL);
    std::lock_guard<std::recursive_mutex> lock(worker->workerMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->context) {
        DispatchEventHandled(extensionId, generationId, eventName, false);
        return false;
    }
    bool success = worker->context->DispatchEvent(eventName, payloadJson);
    KiwiExtensionRegistry::GetInstance().RecordEventResult(extensionId, worker->generationId, success);
    DispatchEventHandled(extensionId, generationId, eventName, success);
    return success;
}

bool V8IsolateManager::FireTimer(const std::string& extensionId, int generationId, int timerId) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) return false;
    ScopedKiwiExecutionGuard guard(extensionId, worker->generationId, "FireTimer", 15000ULL);
    std::lock_guard<std::recursive_mutex> lock(worker->workerMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->context) return false;
    return worker->context->FireTimer(timerId);
}

void V8IsolateManager::ResolveHostCall(const std::string& extensionId, int generationId, const std::string& requestId, const std::string& resultJson, const std::string& errorMsg) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) return;
    ScopedKiwiExecutionGuard guard(extensionId, worker->generationId, "ResolveHostCall", 15000ULL);
    std::lock_guard<std::recursive_mutex> lock(worker->workerMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->context) return;
    worker->context->ResolveHostCall(requestId, resultJson, errorMsg);
}

bool V8IsolateManager::StopWorker(const std::string& extensionId, int generationId) {
    std::shared_ptr<WorkerInstance> toDispose;
    {
        std::lock_guard<std::mutex> regLock(m_registryMutex);
        auto it = m_workers.find(extensionId);
        if (it == m_workers.end()) return false;
        if (generationId > 0 && it->second->generationId != generationId) return false;
        toDispose = it->second;
        m_workers.erase(it);
    }

    KiwiServiceWorkerTaskQueue::GetInstance().DeactivateExtension(extensionId);
    KiwiMessageRouter::GetInstance().CloseAllPortsForExtension(extensionId);
    KiwiExtensionRegistry::GetInstance().TransitionState(
        extensionId, toDispose->generationId, KiwiWorkerLifecycleState::STOPPING);
    LOGI("Stopping V8 isolate for extension %s (gen %d)", extensionId.c_str(), toDispose->generationId);
    DisposeWorkerInstance(toDispose);
    KiwiExtensionRegistry::GetInstance().TransitionState(
        extensionId, toDispose->generationId, KiwiWorkerLifecycleState::DORMANT);
    return true;
}

void V8IsolateManager::StopAllWorkers() {
    std::vector<std::shared_ptr<WorkerInstance>> toDispose;
    {
        std::lock_guard<std::mutex> regLock(m_registryMutex);
        toDispose.reserve(m_workers.size());
        for (auto& pair : m_workers) {
            toDispose.push_back(pair.second);
        }
        m_workers.clear();
    }

    LOGI("Stopping all V8 workers (%zu active)", toDispose.size());
    for (auto& instance : toDispose) {
        DisposeWorkerInstance(instance);
    }
}

size_t V8IsolateManager::GetHeapUsage(const std::string& extensionId, int generationId) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) return 0;
    std::lock_guard<std::recursive_mutex> lock(worker->workerMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->context) return 0;
    return worker->context->GetHeapAllocated();
}

bool V8IsolateManager::TerminateWorkerExecution(const std::string& extensionId, int generationId) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) return false;
#if ORION_HAS_V8
    std::lock_guard<std::mutex> isoLock(worker->isolatePtrMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->isolate) return false;
    LOGE("[OrionV8] CPU watchdog forcing TerminateExecution for extension %s (gen %d)",
         extensionId.c_str(), worker->generationId);
    worker->isolate->TerminateExecution();
    return true;
#else
    return false;
#endif
}

bool V8IsolateManager::NotifyWorkerLowMemory(const std::string& extensionId, int generationId) {
    auto worker = FindWorker(extensionId, generationId);
    if (!worker) return false;
    std::lock_guard<std::recursive_mutex> lock(worker->workerMutex);
    if (worker->disposed.load(std::memory_order_acquire) || !worker->context) return false;
    return worker->context->NotifyLowMemory();
}

} // namespace orion::v8runtime
