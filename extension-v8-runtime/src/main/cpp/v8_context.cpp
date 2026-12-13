#include "v8_context.h"
#include "v8_runtime.h"
#include "v8_jni.h"
#include "v8_value_converter.h"
#include "kiwi_url_loader_factory.h"
#include "kiwi_extension_api_dispatcher.h"
#include "kiwi_message_router.h"
#include <sstream>
#include <algorithm>
#include <cctype>
#include <filesystem>
#include <fstream>
#include <cstdint>


namespace orion::v8runtime {

V8ExtensionContext::V8ExtensionContext(const std::string& extensionId, int generationId, bool isModule)
    : m_extensionId(extensionId), m_generationId(generationId), m_isModule(isModule) {}

V8ExtensionContext::~V8ExtensionContext() {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
#if ORION_HAS_V8
    if (m_isolate) {
        v8::Locker locker(m_isolate);
        v8::Isolate::Scope isolate_scope(m_isolate);
        v8::HandleScope handle_scope(m_isolate);
        m_isolate->CancelTerminateExecution();
        if (!m_context.IsEmpty()) {
            v8::Local<v8::Context> ctx = v8::Local<v8::Context>::New(m_isolate, m_context);
            if (!ctx.IsEmpty()) {
                v8::Context::Scope context_scope(ctx);
                ctx->SetAlignedPointerInEmbedderData(0, nullptr, v8::kEmbedderDataTypeTagDefault);
            }
        }
        m_modules.clear();
        m_jsonModuleSources.clear();
        if (!m_context.IsEmpty()) {
            m_context.Reset();
        }
        m_isolate = nullptr;
    } else {
        m_modules.clear();
        m_jsonModuleSources.clear();
    }
#endif
    m_pendingCalls.clear();
}

#if ORION_HAS_V8
std::string V8ExtensionContext::FormatException(
    v8::Isolate* isolate,
    v8::Local<v8::Context> context,
    const v8::TryCatch& tryCatch) {
    if (!isolate) return "unknown";
    v8::HandleScope scope(isolate);
    std::string formatted;
    if (!tryCatch.Exception().IsEmpty()) {
        v8::String::Utf8Value err(isolate, tryCatch.Exception());
        if (*err) formatted = *err;
    }
    if (formatted.empty()) {
        formatted = "unknown error";
    }
    v8::Local<v8::Message> msg = tryCatch.Message();
    if (!msg.IsEmpty()) {
        v8::String::Utf8Value resource(isolate, msg->GetScriptResourceName());
        int line = !context.IsEmpty() ? msg->GetLineNumber(context).FromMaybe(0) : 0;
        int col = !context.IsEmpty() ? msg->GetStartColumn(context).FromMaybe(-1) : -1;
        if (*resource || line > 0) {
            formatted += " [";
            formatted += (*resource && **resource) ? *resource : "worker.js";
            if (line > 0) {
                formatted += ":" + std::to_string(line);
                if (col >= 0) formatted += ":" + std::to_string(col + 1);
            }
            formatted += "]";
        }
    }
    v8::Local<v8::Value> stackVal;
    if (!context.IsEmpty() && tryCatch.StackTrace(context).ToLocal(&stackVal) && !stackVal.IsEmpty() && stackVal->IsString()) {
        v8::String::Utf8Value stack(isolate, stackVal);
        if (*stack && **stack) {
            std::string stackStr(*stack);
            if (stackStr.size() > 1024) {
                stackStr.resize(1024);
                stackStr += "...";
            }
            if (formatted.find(stackStr) == std::string::npos) {
                formatted += "\n" + stackStr;
            }
        }
    }
    return formatted;
}
bool V8ExtensionContext::Initialize(v8::Isolate* isolate, const std::string& scriptPath, const std::string& bootstrapScript,
                                     const std::string& moduleSourcesBlob, const std::string& extensionRootPath) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    m_isolate = isolate;
    m_scriptPath = CanonicalModulePath(scriptPath);
    m_bootstrapScript = bootstrapScript;
    m_extensionRootPath = extensionRootPath;
    m_currentScriptPath = m_scriptPath;

    if (!m_isolate) return false;

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: V8 context initialization | Status: START | Extension: %s | Generation: %d",
                         m_extensionId.c_str(), m_generationId);

    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    v8::HandleScope handle_scope(m_isolate);
    m_isolate->SetMicrotasksPolicy(v8::MicrotasksPolicy::kAuto);

    v8::Local<v8::ObjectTemplate> global = v8::ObjectTemplate::New(m_isolate);
    v8::Local<v8::Context> context = v8::Context::New(m_isolate, nullptr, global);
    if (context.IsEmpty()) {
        DispatchWorkerError(m_extensionId, m_generationId, "Failed creating V8 context");
        return false;
    }
    m_context.Reset(m_isolate, context);

    v8::Context::Scope context_scope(context);
    context->SetAlignedPointerInEmbedderData(0, this, v8::kEmbedderDataTypeTagDefault);
    m_isolate->SetHostImportModuleDynamicallyCallback(ImportModuleDynamicallyCallback);

    if (m_extensionRootPath.empty()) {
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: V8 context initialization | Status: ERROR | Extension: %s | Generation: %d | Reason: Missing extension root path",
                             m_extensionId.c_str(), m_generationId);
        LOGE("Missing extension root path for %s", m_extensionId.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, "Missing extension root path");
        return false;
    }

    if (!InstallHostBindings(context)) {
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: V8 context initialization | Status: ERROR | Extension: %s | Generation: %d | Reason: Failed installing native host bindings",
                             m_extensionId.c_str(), m_generationId);
        LOGE("Failed installing native host bindings for %s", m_extensionId.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, "Failed installing native host bindings");
        return false;
    }

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: V8 context initialization | Status: SUCCESS | Extension: %s | Generation: %d",
                         m_extensionId.c_str(), m_generationId);

    if (!m_moduleSources.empty()) {
        m_moduleSources.clear();
    }
    if (!moduleSourcesBlob.empty() && !ParseModuleSourcesBlob(moduleSourcesBlob)) {
        LOGE("Invalid module source blob for %s", m_extensionId.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, "Invalid module source blob");
        return false;
    }

    if (!m_bootstrapScript.empty()) {
        LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: bootstrap compilation | Status: START | Extension: %s | Generation: %d | Bytes: %zu",
                             m_extensionId.c_str(), m_generationId, m_bootstrapScript.size());
        v8::TryCatch try_catch(m_isolate);
        v8::Local<v8::String> source;
        if (!v8::String::NewFromUtf8(m_isolate, m_bootstrapScript.c_str(), v8::NewStringType::kNormal).ToLocal(&source)) {
            DispatchWorkerError(m_extensionId, m_generationId, "Bootstrap script invalid UTF-8 or OOM");
            return false;
        }
        v8::Local<v8::String> bootstrapName = v8::String::NewFromUtf8Literal(m_isolate, "orion://bootstrap.js");
        v8::ScriptOrigin bootstrapOrigin(bootstrapName);
        v8::Local<v8::Script> script;
        if (!v8::Script::Compile(context, source, &bootstrapOrigin).ToLocal(&script)) {
            if (try_catch.HasTerminated()) {
                m_isolate->CancelTerminateExecution();
                DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
                return false;
            }
            const std::string errText = FormatException(m_isolate, context, try_catch);
            LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: bootstrap compilation | Status: ERROR | Extension: %s | Generation: %d | Error: %s",
                                 m_extensionId.c_str(), m_generationId, errText.c_str());
            LOGE("Failed compiling bootstrap for %s: %s", m_extensionId.c_str(), errText.c_str());
            DispatchWorkerError(m_extensionId, m_generationId, std::string("Bootstrap compile error: ") + errText);
            return false;
        }
        v8::Local<v8::Value> result;
        if (!script->Run(context).ToLocal(&result)) {
            if (try_catch.HasTerminated()) {
                m_isolate->CancelTerminateExecution();
                DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
                return false;
            }
            const std::string errText = FormatException(m_isolate, context, try_catch);
            LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: bootstrap compilation | Status: ERROR | Extension: %s | Generation: %d | RunError: %s",
                                 m_extensionId.c_str(), m_generationId, errText.c_str());
            LOGE("Failed running bootstrap for %s: %s", m_extensionId.c_str(), errText.c_str());
            DispatchWorkerError(m_extensionId, m_generationId, std::string("Bootstrap execution error: ") + errText);
            return false;
        }
        m_isolate->PerformMicrotaskCheckpoint();
        V8EngineRuntime::PumpMessageLoop(m_isolate);
        LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: bootstrap compilation | Status: SUCCESS | Extension: %s | Generation: %d",
                             m_extensionId.c_str(), m_generationId);
    }

    if (m_isModule) {
        const std::string entryPath = CanonicalModulePath(m_scriptPath);
        if (!InitializeModule(context, entryPath)) {
            LOGE("Failed initializing module worker %s entry=%s", m_extensionId.c_str(), entryPath.c_str());
            return false;
        }
    }

    LOGI("Initialized real V8 Context for extension %s (gen %d, module=%d)",
         m_extensionId.c_str(), m_generationId, m_isModule ? 1 : 0);
    return true;
}

bool V8ExtensionContext::ExecuteScript(const std::string& scriptContent) {
    return ExecuteScriptWithResult(scriptContent, nullptr);
}

bool V8ExtensionContext::ReadScriptFromExtensionRoot(
    const std::string& relativePath,
    std::string& outSource,
    std::uintmax_t maxBytes,
    std::string* outError) const {
    return KiwiUrlLoaderFactory::GetInstance().LoadScriptFromRoot(
        m_extensionId,
        m_extensionRootPath,
        relativePath,
        outSource,
        static_cast<uint64_t>(maxBytes),
        outError);
}

bool V8ExtensionContext::ExecuteScriptFile(const std::string& relativePath) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    constexpr std::uintmax_t kMaxDiskScriptBytes = 16ULL * 1024ULL * 1024ULL;
    std::string source;
    std::string readErr;
    const std::string targetPath = relativePath.empty() ? m_scriptPath : CanonicalModulePath(relativePath);
    if (!ReadScriptFromExtensionRoot(targetPath, source, kMaxDiskScriptBytes, &readErr)) {
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Disk script load failed (") + targetPath + "): " + readErr);
        return false;
    }
    m_currentScriptPath = targetPath;
    return ExecuteScriptWithResult(source, nullptr);
}

bool V8ExtensionContext::ExecuteScriptWithResult(const std::string& scriptContent, std::string* resultJson) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    if (!m_isolate || m_context.IsEmpty()) return false;
    if (resultJson) resultJson->clear();

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: START | Extension: %s | Generation: %d | Bytes: %zu",
                         m_extensionId.c_str(), m_generationId, scriptContent.size());

    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    v8::HandleScope handle_scope(m_isolate);
    v8::Local<v8::Context> context = v8::Local<v8::Context>::New(m_isolate, m_context);
    v8::Context::Scope context_scope(context);

    v8::TryCatch try_catch(m_isolate);
    v8::Local<v8::String> source;
    if (!v8::String::NewFromUtf8(m_isolate, scriptContent.c_str(), v8::NewStringType::kNormal).ToLocal(&source)) {
        DispatchWorkerError(m_extensionId, m_generationId, "Script source invalid UTF-8 or OOM");
        return false;
    }
    const std::string originLabel = m_currentScriptPath.empty()
        ? (m_scriptPath.empty() ? std::string("orion://worker.js") : m_scriptPath)
        : m_currentScriptPath;
    v8::Local<v8::String> resourceName;
    if (!v8::String::NewFromUtf8(m_isolate, originLabel.c_str(), v8::NewStringType::kNormal).ToLocal(&resourceName)) {
        resourceName = v8::String::NewFromUtf8Literal(m_isolate, "orion://worker.js");
    }
    v8::ScriptOrigin origin(resourceName);

    v8::Local<v8::Script> script;
    if (!v8::Script::Compile(context, source, &origin).ToLocal(&script)) {
        if (try_catch.HasTerminated()) {
            m_isolate->CancelTerminateExecution();
            DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
            return false;
        }
        const std::string errText = FormatException(m_isolate, context, try_catch);
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: ERROR | Extension: %s | Generation: %d | Error: %s",
                             m_extensionId.c_str(), m_generationId, errText.c_str());
        LOGE("Compilation error in %s: %s", m_extensionId.c_str(), errText.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Script compile error: ") + errText);
        return false;
    }

    v8::Local<v8::Value> result;
    if (!script->Run(context).ToLocal(&result)) {
        if (try_catch.HasTerminated()) {
            m_isolate->CancelTerminateExecution();
            DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
            return false;
        }
        const std::string errText = FormatException(m_isolate, context, try_catch);
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: ERROR | Extension: %s | Generation: %d | RunError: %s",
                             m_extensionId.c_str(), m_generationId, errText.c_str());
        LOGE("Execution error in %s: %s", m_extensionId.c_str(), errText.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Script execution error: ") + errText);
        return false;
    }

    if (resultJson) {
        *resultJson = orion::v8bridge::ValueToJson(m_isolate, result);
    }

    m_isolate->PerformMicrotaskCheckpoint();
    V8EngineRuntime::PumpMessageLoop(m_isolate);

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: SUCCESS | Extension: %s | Generation: %d",
                         m_extensionId.c_str(), m_generationId);

    LOGI("Executed script in V8 context for extension %s (length %zu bytes)",
         m_extensionId.c_str(), scriptContent.size());
    return true;
}

bool V8ExtensionContext::ImportScriptsSync(const std::vector<std::string>& scriptUrls) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    if (!m_isolate || m_context.IsEmpty()) return false;
    if (m_isModule) {
        m_isolate->ThrowException(v8::Exception::TypeError(
            v8::String::NewFromUtf8Literal(m_isolate, "importScripts() is not available in module workers")));
        return false;
    }
    if (scriptUrls.empty()) return true;

    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    v8::HandleScope handle_scope(m_isolate);
    v8::Local<v8::Context> context = v8::Local<v8::Context>::New(m_isolate, m_context);
    v8::Context::Scope context_scope(context);

    if (m_extensionRootPath.empty()) {
        m_isolate->ThrowException(v8::Exception::Error(
            v8::String::NewFromUtf8Literal(m_isolate, "importScripts(): extension root is unavailable")));
        return false;
    }

    const std::string originalScript = m_currentScriptPath.empty() ? m_scriptPath : m_currentScriptPath;
    std::string baseScript = originalScript.empty() ? m_scriptPath : originalScript;

    for (const auto& rawUrl : scriptUrls) {
        if (rawUrl.empty()) {
            m_isolate->ThrowException(v8::Exception::TypeError(
                v8::String::NewFromUtf8Literal(m_isolate, "importScripts(): empty URL")));
            return false;
        }

        std::string url = rawUrl;
        const size_t queryCut = url.find_first_of("?#");
        if (queryCut != std::string::npos) {
            url.erase(queryCut);
        }
        if (url.rfind("chrome-extension://", 0) == 0 ||
            url.rfind("swift-extension://", 0) == 0 ||
            url.rfind("moz-extension://", 0) == 0) {
            const auto scheme = url.find("://");
            const auto slash = scheme == std::string::npos ? std::string::npos : url.find('/', scheme + 3);
            const std::string host = slash == std::string::npos ? url.substr(scheme + 3) : url.substr(scheme + 3, slash - (scheme + 3));
            if (!host.empty() && host != m_extensionId) {
                m_isolate->ThrowException(v8::Exception::Error(
                    v8::String::NewFromUtf8Literal(m_isolate, "importScripts(): cross-extension URL is not allowed")));
                return false;
            }
            url = slash == std::string::npos ? "" : url.substr(slash + 1);
        } else if (url.find("://") != std::string::npos) {
            m_isolate->ThrowException(v8::Exception::TypeError(
                v8::String::NewFromUtf8Literal(m_isolate, "importScripts(): remote URLs are not allowed")));
            return false;
        }

        const std::string relative = KiwiUrlLoaderFactory::ResolveRelativeSpecifier(baseScript, url);
        if (relative.empty()) {
            m_isolate->ThrowException(v8::Exception::TypeError(
                v8::String::NewFromUtf8Literal(m_isolate, "importScripts(): invalid script URL")));
            return false;
        }

        constexpr std::uintmax_t kMaxImportedScriptBytes = 24ULL * 1024ULL * 1024ULL;
        std::string source;
        std::string loadError;
        if (!ReadScriptFromExtensionRoot(relative, source, kMaxImportedScriptBytes, &loadError)) {
            const std::string errMsg = std::string("importScripts(): failed loading ") + relative +
                (loadError.empty() ? "" : (": " + loadError));
            m_isolate->ThrowException(v8::Exception::Error(
                v8::String::NewFromUtf8(m_isolate, errMsg.c_str(), v8::NewStringType::kNormal)
                    .FromMaybe(v8::String::NewFromUtf8Literal(m_isolate, "importScripts(): script not found"))));
            return false;
        }

        v8::Local<v8::String> localSourceName;
        v8::Local<v8::String> localSourceText;
        if (!v8::String::NewFromUtf8(m_isolate, relative.c_str(), v8::NewStringType::kNormal).ToLocal(&localSourceName) ||
            !v8::String::NewFromUtf8(m_isolate, source.c_str(), v8::NewStringType::kNormal).ToLocal(&localSourceText)) {
            m_isolate->ThrowException(v8::Exception::Error(
                v8::String::NewFromUtf8Literal(m_isolate, "importScripts(): invalid UTF-8 source")));
            return false;
        }

        v8::ScriptOrigin origin(localSourceName);
        v8::ScriptCompiler::Source compilerSource(localSourceText, origin);
        v8::TryCatch tryCatch(m_isolate);
        v8::Local<v8::Script> script;
        if (!v8::ScriptCompiler::Compile(context, &compilerSource).ToLocal(&script)) {
            const std::string message = std::string("importScripts compile error in ") + relative + ": " +
                FormatException(m_isolate, context, tryCatch);
            LOGE("%s", message.c_str());
            DispatchWorkerError(m_extensionId, m_generationId, message);
            tryCatch.ReThrow();
            return false;
        }

        const std::string previousScript = m_currentScriptPath;
        m_currentScriptPath = relative;
        v8::Local<v8::Value> result;
        const bool ran = script->Run(context).ToLocal(&result);
        m_currentScriptPath = previousScript.empty() ? baseScript : previousScript;
        if (!ran) {
            const std::string message = std::string("importScripts runtime error in ") + relative + ": " +
                FormatException(m_isolate, context, tryCatch);
            DispatchWorkerError(m_extensionId, m_generationId, message);
            tryCatch.ReThrow();
            return false;
        }

        baseScript = originalScript.empty() ? m_scriptPath : originalScript;
    }

    m_isolate->PerformMicrotaskCheckpoint();
    V8EngineRuntime::PumpMessageLoop(m_isolate);
    return true;
}

size_t V8ExtensionContext::GetHeapAllocated() {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
#if ORION_HAS_V8
    if (!m_isolate || m_context.IsEmpty()) return 0;
    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    v8::HeapStatistics statistics;
    m_isolate->GetHeapStatistics(&statistics);
    return statistics.used_heap_size();
#else
    return 0;
#endif
}

bool V8ExtensionContext::DispatchEvent(const std::string& eventName, const std::string& payloadJson) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    if (!m_isolate || m_context.IsEmpty()) return false;

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: first lifecycle event dispatch | Status: START | Extension: %s | Generation: %d | Event: %s",
                         m_extensionId.c_str(), m_generationId, eventName.c_str());

    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    v8::HandleScope handle_scope(m_isolate);
    v8::Local<v8::Context> context = v8::Local<v8::Context>::New(m_isolate, m_context);
    v8::Context::Scope context_scope(context);

    v8::TryCatch try_catch(m_isolate);
    v8::Local<v8::Value> dispatchValue;
    v8::Local<v8::String> dispatchName = v8::String::NewFromUtf8Literal(m_isolate, "__orionDispatchEvent");
    if (!context->Global()->Get(context, dispatchName).ToLocal(&dispatchValue) || !dispatchValue->IsFunction()) {
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: first lifecycle event dispatch | Status: ERROR | Extension: %s | Generation: %d | Reason: Missing __orionDispatchEvent",
                             m_extensionId.c_str(), m_generationId);
        LOGE("Missing __orionDispatchEvent for extension %s", m_extensionId.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, "Missing __orionDispatchEvent in worker context");
        return false;
    }
    v8::Local<v8::String> eventValue;
    if (!v8::String::NewFromUtf8(m_isolate, eventName.c_str(), v8::NewStringType::kNormal).ToLocal(&eventValue)) {
        DispatchWorkerError(m_extensionId, m_generationId, "Invalid UTF-8 event name");
        return false;
    }
    v8::Local<v8::Value> payloadValue;
    if (payloadJson.empty()) {
        payloadValue = v8::Null(m_isolate);
    } else {
        bool parseOk = false;
        payloadValue = orion::v8bridge::JsonToValue(m_isolate, context, payloadJson, &parseOk);
        if (!parseOk || payloadValue.IsEmpty()) {
            LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: first lifecycle event dispatch | Status: ERROR | Extension: %s | Generation: %d | Reason: Invalid payload JSON",
                                 m_extensionId.c_str(), m_generationId);
            LOGE("Invalid event payload JSON for %s/%s", m_extensionId.c_str(), eventName.c_str());
            DispatchWorkerError(m_extensionId, m_generationId, std::string("Invalid event payload JSON for ") + eventName);
            return false;
        }
    }
    v8::Local<v8::Value> argv[2] = { eventValue, payloadValue };
    if (v8::Local<v8::Function>::Cast(dispatchValue)->Call(context, context->Global(), 2, argv).IsEmpty()) {
        if (try_catch.HasTerminated()) {
            m_isolate->CancelTerminateExecution();
            DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
            return false;
        }
        v8::String::Utf8Value err(m_isolate, try_catch.Exception());
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: first lifecycle event dispatch | Status: ERROR | Extension: %s | Generation: %d | Error: %s",
                             m_extensionId.c_str(), m_generationId, *err ? *err : "unknown");
        LOGE("Event dispatch exception '%s' to %s: %s", eventName.c_str(), m_extensionId.c_str(), *err ? *err : "unknown");
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Event dispatch exception in ") + eventName + ": " + (*err ? *err : "unknown"));
        return false;
    }
    m_isolate->PerformMicrotaskCheckpoint();
    V8EngineRuntime::PumpMessageLoop(m_isolate);
    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: first lifecycle event dispatch | Status: SUCCESS | Extension: %s | Generation: %d | Event: %s",
                         m_extensionId.c_str(), m_generationId, eventName.c_str());
    LOGI("Dispatched event '%s' to extension %s", eventName.c_str(), m_extensionId.c_str());
    return true;
}

void V8ExtensionContext::ResolveHostCall(const std::string& requestId, const std::string& resultJson, const std::string& errorMsg, bool pumpMicrotasks) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    if (!m_isolate || m_context.IsEmpty()) return;

    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    v8::HandleScope handle_scope(m_isolate);
    v8::Local<v8::Context> context = v8::Local<v8::Context>::New(m_isolate, m_context);
    v8::Context::Scope context_scope(context);

    v8::TryCatch try_catch(m_isolate);
    v8::Local<v8::Value> resolveValue;
    v8::Local<v8::String> resolveName = v8::String::NewFromUtf8Literal(m_isolate, "__orionResolveHostCall");
    if (!context->Global()->Get(context, resolveName).ToLocal(&resolveValue) || !resolveValue->IsFunction()) return;
    v8::Local<v8::String> requestValue;
    if (!v8::String::NewFromUtf8(m_isolate, requestId.c_str(), v8::NewStringType::kNormal).ToLocal(&requestValue)) return;
    v8::Local<v8::Value> resultValue = v8::Null(m_isolate);
    if (!resultJson.empty()) {
        v8::Local<v8::String> resultSource;
        if (v8::String::NewFromUtf8(m_isolate, resultJson.c_str(), v8::NewStringType::kNormal).ToLocal(&resultSource)) {
            v8::TryCatch parseTryCatch(m_isolate);
            if (!v8::JSON::Parse(context, resultSource).ToLocal(&resultValue) || parseTryCatch.HasCaught()) {
                parseTryCatch.Reset();
                resultValue = resultSource;
            }
        }
    }
    v8::Local<v8::String> errorValue;
    if (!v8::String::NewFromUtf8(m_isolate, errorMsg.c_str(), v8::NewStringType::kNormal).ToLocal(&errorValue)) {
        errorValue = v8::String::Empty(m_isolate);
    }
    v8::Local<v8::Value> argv[3] = { requestValue, resultValue, errorValue };
    if (v8::Local<v8::Function>::Cast(resolveValue)->Call(context, context->Global(), 3, argv).IsEmpty()) {
        if (try_catch.HasTerminated()) {
            m_isolate->CancelTerminateExecution();
            DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
            return;
        }
        v8::String::Utf8Value err(m_isolate, try_catch.Exception());
        LOGE("Host-call response callback failed for %s: %s", m_extensionId.c_str(), *err ? *err : "unknown");
        return;
    }
    if (pumpMicrotasks) {
        m_isolate->PerformMicrotaskCheckpoint();
        V8EngineRuntime::PumpMessageLoop(m_isolate);
    }
}

std::string V8ExtensionContext::CanonicalModulePath(const std::string& path) const {
    std::string p = path;
    std::replace(p.begin(), p.end(), '\\', '/');
    if (p.rfind("chrome-extension://", 0) == 0 || p.rfind("swift-extension://", 0) == 0) {
        const auto slash = p.find('/', p.find("://") + 3);
        p = slash == std::string::npos ? "" : p.substr(slash + 1);
    }
    while (!p.empty() && p.front() == '/') p.erase(p.begin());
    std::vector<std::string> parts;
    std::stringstream ss(p);
    std::string part;
    while (std::getline(ss, part, '/')) {
        if (part.empty() || part == ".") continue;
        if (part == "..") {
            if (!parts.empty()) parts.pop_back();
            else return "";
        } else {
            parts.push_back(part);
        }
    }
    std::ostringstream out;
    for (size_t i = 0; i < parts.size(); ++i) {
        if (i) out << '/';
        out << parts[i];
    }
    return out.str();
}

bool V8ExtensionContext::ParseModuleSourcesBlob(const std::string& blob) {
    size_t pos = 0;
    while (pos < blob.size()) {
        const size_t sep1 = blob.find(':', pos);
        if (sep1 == std::string::npos) return false;
        size_t keyLen = 0;
        try { keyLen = static_cast<size_t>(std::stoul(blob.substr(pos, sep1 - pos))); }
        catch (...) { return false; }
        pos = sep1 + 1;
        if (keyLen > blob.size() - pos) return false;
        const std::string key = CanonicalModulePath(blob.substr(pos, keyLen));
        pos += keyLen;
        const size_t sep2 = blob.find(':', pos);
        if (sep2 == std::string::npos) return false;
        size_t srcLen = 0;
        try { srcLen = static_cast<size_t>(std::stoul(blob.substr(pos, sep2 - pos))); }
        catch (...) { return false; }
        pos = sep2 + 1;
        if (srcLen > blob.size() - pos) return false;
        const std::string source = blob.substr(pos, srcLen);
        pos += srcLen;
        if (key.empty()) return false;
        m_moduleSources[key] = source;
    }
    return true;
}

std::string V8ExtensionContext::ResolveModulePath(const std::string& referrer, const std::string& specifier) const {
    if (specifier.empty()) return "";
    const std::string candidate = KiwiUrlLoaderFactory::ResolveRelativeSpecifier(referrer, specifier);
    if (candidate.empty()) return "";
    if (m_moduleSources.find(candidate) != m_moduleSources.end()) {
        return candidate;
    }
    std::string resolvedRel;
    std::string resolvedDisk;
    if (!m_extensionRootPath.empty() &&
        KiwiUrlLoaderFactory::GetInstance().ResolveModuleCandidate(
            m_extensionRootPath, candidate, resolvedRel, resolvedDisk, nullptr)) {
        return resolvedRel;
    }
    // Check in-memory bundle suffixes if root disk path isn't present.
    const char* suffixes[] = {".js", ".mjs", "/index.js", "/index.mjs"};
    for (const char* suffix : suffixes) {
        const std::string probe = candidate + suffix;
        if (m_moduleSources.find(probe) != m_moduleSources.end()) {
            return probe;
        }
    }
    return candidate;
}

v8::MaybeLocal<v8::Value> V8ExtensionContext::SyntheticJsonModuleEvalCallback(
    v8::Local<v8::Context> context,
    v8::Local<v8::Module> module) {
    v8::Isolate* isolate = v8::Isolate::GetCurrent();
    if (!isolate || context.IsEmpty() || module.IsEmpty()) return v8::MaybeLocal<v8::Value>();
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self) return v8::MaybeLocal<v8::Value>();

    auto it = self->m_jsonModuleSources.find(module->GetIdentityHash());
    if (it == self->m_jsonModuleSources.end()) {
        isolate->ThrowException(v8::Exception::Error(
            v8::String::NewFromUtf8Literal(isolate, "Missing JSON module payload")));
        return v8::MaybeLocal<v8::Value>();
    }

    v8::TryCatch tc(isolate);
    v8::Local<v8::String> jsonSrc;
    v8::Local<v8::Value> parsed;
    if (!v8::String::NewFromUtf8(isolate, it->second.c_str(), v8::NewStringType::kNormal).ToLocal(&jsonSrc) ||
        !v8::JSON::Parse(context, jsonSrc).ToLocal(&parsed)) {
        if (tc.HasCaught()) tc.ReThrow();
        else isolate->ThrowException(v8::Exception::SyntaxError(
            v8::String::NewFromUtf8Literal(isolate, "Invalid JSON module")));
        return v8::MaybeLocal<v8::Value>();
    }

    v8::Local<v8::String> defaultName = v8::String::NewFromUtf8Literal(isolate, "default");
    if (module->SetSyntheticModuleExport(isolate, defaultName, parsed).IsNothing()) {
        return v8::MaybeLocal<v8::Value>();
    }

    v8::Local<v8::Promise::Resolver> resolver;
    if (!v8::Promise::Resolver::New(context).ToLocal(&resolver)) {
        return v8::MaybeLocal<v8::Value>();
    }
    resolver->Resolve(context, v8::Undefined(isolate)).FromMaybe(false);
    return resolver->GetPromise();
}

v8::MaybeLocal<v8::Module> V8ExtensionContext::ResolveModuleCallback(
    v8::Local<v8::Context> context,
    v8::Local<v8::String> specifier,
    v8::Local<v8::FixedArray> import_attributes,
    v8::Local<v8::Module> referrer) {
    (void)import_attributes;
    if (context.IsEmpty() || referrer.IsEmpty()) return v8::MaybeLocal<v8::Module>();
    v8::Isolate* isolate = v8::Isolate::GetCurrent();
    if (!isolate) return v8::MaybeLocal<v8::Module>();
    v8::EscapableHandleScope handle_scope(isolate);
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self) return v8::MaybeLocal<v8::Module>();
    v8::String::Utf8Value spec(isolate, specifier);
    std::string referrerPath;
    const int refHash = referrer->GetIdentityHash();
    auto refIt = self->m_modules.find("#" + std::to_string(refHash));
    if (refIt != self->m_modules.end()) {
        for (const auto& pair : self->m_modules) {
            if (pair.second.IsEmpty()) continue;
            if (pair.second.Get(isolate)->GetIdentityHash() == refHash && pair.first.rfind("#", 0) != 0) {
                referrerPath = pair.first;
                break;
            }
        }
    }
    if (referrerPath.empty()) {
        for (const auto& pair : self->m_modules) {
            if (pair.first.rfind("#", 0) == 0) continue;
            if (!pair.second.IsEmpty() && pair.second.Get(isolate)->GetIdentityHash() == refHash) {
                referrerPath = pair.first;
                break;
            }
        }
    }
    const std::string resolved = self->ResolveModulePath(referrerPath, *spec ? *spec : "");
    if (resolved.empty()) return v8::MaybeLocal<v8::Module>();
    v8::Local<v8::Module> compiled;
    if (!self->CompileModule(context, resolved, false).ToLocal(&compiled)) return v8::MaybeLocal<v8::Module>();
    return handle_scope.Escape(compiled);
}

v8::MaybeLocal<v8::Module> V8ExtensionContext::CompileModule(
    v8::Local<v8::Context> context, const std::string& modulePath, bool isJsonModule) {
    if (modulePath.empty()) return v8::MaybeLocal<v8::Module>();
    std::string lowerPath = modulePath;
    for (char& ch : lowerPath) ch = static_cast<char>(std::tolower(static_cast<unsigned char>(ch)));
    const bool treatAsJson = isJsonModule ||
        (lowerPath.size() >= 5 && lowerPath.compare(lowerPath.size() - 5, 5, ".json") == 0);

    auto existing = m_modules.find(modulePath);
    if (existing != m_modules.end() && !existing->second.IsEmpty()) {
        v8::Isolate* isolate = v8::Isolate::GetCurrent();
        if (isolate) return existing->second.Get(isolate);
    }

    auto sourceIt = m_moduleSources.find(modulePath);
    if (sourceIt == m_moduleSources.end() && !m_extensionRootPath.empty()) {
        constexpr std::uintmax_t kMaxModuleBytes = 24ULL * 1024ULL * 1024ULL;
        std::string loaded;
        bool loadedOk = false;
        if (treatAsJson) {
            KiwiLoadedAsset asset;
            if (KiwiUrlLoaderFactory::GetInstance().LoadAsset(m_extensionId, modulePath, asset, kMaxModuleBytes, nullptr)) {
                loaded = std::move(asset.bytes);
                loadedOk = true;
            }
        } else {
            loadedOk = ReadScriptFromExtensionRoot(modulePath, loaded, kMaxModuleBytes, nullptr);
        }
        if (loadedOk) {
            auto inserted = m_moduleSources.emplace(modulePath, std::move(loaded));
            sourceIt = inserted.first;
        }
    }
    if (sourceIt == m_moduleSources.end()) {
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Module not found: ") + modulePath);
        return v8::MaybeLocal<v8::Module>();
    }

    v8::Isolate* isolate = v8::Isolate::GetCurrent();
    if (!isolate) return v8::MaybeLocal<v8::Module>();

    v8::EscapableHandleScope scope(isolate);
    v8::TryCatch tc(isolate);
    v8::Local<v8::String> localName;
    if (!v8::String::NewFromUtf8(isolate, modulePath.c_str(), v8::NewStringType::kNormal).ToLocal(&localName)) {
        return v8::MaybeLocal<v8::Module>();
    }

    if (treatAsJson) {
        v8::Local<v8::String> defaultName = v8::String::NewFromUtf8Literal(isolate, "default");
        v8::Local<v8::String> exports[1] = {defaultName};
        v8::Local<v8::Module> jsonModule = v8::Module::CreateSyntheticModule(
            isolate,
            localName,
            v8::MemorySpan<const v8::Local<v8::String>>(exports, 1),
            SyntheticJsonModuleEvalCallback);
        if (jsonModule.IsEmpty()) {
            return v8::MaybeLocal<v8::Module>();
        }
        m_jsonModuleSources[jsonModule->GetIdentityHash()] = sourceIt->second;
        m_modules[modulePath].Reset(isolate, jsonModule);
        m_modules["#" + std::to_string(jsonModule->GetIdentityHash())].Reset(isolate, jsonModule);
        return scope.Escape(jsonModule);
    }

    v8::Local<v8::String> localSrc;
    if (!v8::String::NewFromUtf8(isolate, sourceIt->second.c_str(), v8::NewStringType::kNormal).ToLocal(&localSrc)) {
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Module source invalid UTF-8 in ") + modulePath);
        return v8::MaybeLocal<v8::Module>();
    }

    v8::ScriptOrigin origin(localName, 0, 0, false, -1, v8::Local<v8::Value>(), false, false, true);
    v8::ScriptCompiler::Source source(localSrc, origin);
    v8::Local<v8::Module> module;
    if (!v8::ScriptCompiler::CompileModule(isolate, &source).ToLocal(&module)) {
        const std::string errText = FormatException(isolate, context, tc);
        LOGE("Module compile failed %s: %s", modulePath.c_str(), errText.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Module compile error in ") + modulePath + ": " + errText);
        return v8::MaybeLocal<v8::Module>();
    }

    m_modules[modulePath].Reset(isolate, module);
    const std::string idKey = "#" + std::to_string(module->GetIdentityHash());
    m_modules[idKey].Reset(isolate, module);
    return scope.Escape(module);
}

v8::MaybeLocal<v8::Promise> V8ExtensionContext::ImportModuleDynamicallyCallback(
    v8::Local<v8::Context> context,
    v8::Local<v8::Data> host_defined_options,
    v8::Local<v8::Value> resource_name,
    v8::Local<v8::String> specifier,
    v8::Local<v8::FixedArray> import_attributes) {
    (void)host_defined_options;
    (void)import_attributes;

    v8::Isolate* isolate = v8::Isolate::GetCurrent();
    if (!isolate || context.IsEmpty()) return v8::MaybeLocal<v8::Promise>();
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self) return v8::MaybeLocal<v8::Promise>();

    v8::EscapableHandleScope scope(isolate);
    v8::Local<v8::Promise::Resolver> resolver;
    if (!v8::Promise::Resolver::New(context).ToLocal(&resolver)) {
        return v8::MaybeLocal<v8::Promise>();
    }

    v8::String::Utf8Value specUtf8(isolate, specifier);
    if (!*specUtf8) {
        resolver->Reject(
            context,
            v8::Exception::TypeError(
                v8::String::NewFromUtf8Literal(isolate, "Invalid dynamic import specifier")))
            .FromMaybe(false);
        return scope.Escape(resolver->GetPromise());
    }

    std::string referrerPath;
    if (!resource_name.IsEmpty() && resource_name->IsString()) {
        v8::String::Utf8Value resourceUtf8(isolate, resource_name);
        referrerPath = self->CanonicalModulePath(*resourceUtf8 ? *resourceUtf8 : "");
    }
    const std::string resolved = self->ResolveModulePath(referrerPath, *specUtf8);
    auto module = self->CompileModule(context, resolved, false);
    v8::Local<v8::Module> localModule;
    if (!module.ToLocal(&localModule)) {
        resolver->Reject(
            context,
            v8::Exception::TypeError(
                v8::String::NewFromUtf8Literal(isolate, "Dynamic import target was not found")))
            .FromMaybe(false);
        return scope.Escape(resolver->GetPromise());
    }

    v8::TryCatch tc(isolate);
    if (localModule->GetStatus() == v8::Module::kUninstantiated) {
        if (localModule->InstantiateModule(context, ResolveModuleCallback).IsNothing()) {
            v8::Local<v8::Value> exception = tc.Exception();
            if (exception.IsEmpty()) {
                exception = v8::Exception::Error(
                    v8::String::NewFromUtf8Literal(isolate, "Dynamic module instantiation failed"));
            }
            resolver->Reject(context, exception).FromMaybe(false);
            return scope.Escape(resolver->GetPromise());
        }
    }

    if (localModule->GetStatus() == v8::Module::kInstantiated) {
        v8::Local<v8::Value> evaluation;
        if (!localModule->Evaluate(context).ToLocal(&evaluation)) {
            v8::Local<v8::Value> exception = tc.Exception();
            if (exception.IsEmpty()) {
                exception = v8::Exception::Error(
                    v8::String::NewFromUtf8Literal(isolate, "Dynamic module evaluation failed"));
            }
            resolver->Reject(context, exception).FromMaybe(false);
            return scope.Escape(resolver->GetPromise());
        }
        isolate->PerformMicrotaskCheckpoint();
        V8EngineRuntime::PumpMessageLoop(isolate);
    }

    if (localModule->GetStatus() == v8::Module::kErrored) {
        resolver->Reject(context, localModule->GetException()).FromMaybe(false);
    } else {
        resolver->Resolve(context, localModule->GetModuleNamespace(v8::ModuleImportPhase::kEvaluation)).FromMaybe(false);
    }
    return scope.Escape(resolver->GetPromise());
}

bool V8ExtensionContext::InitializeModule(v8::Local<v8::Context> context, const std::string& modulePath) {
    v8::Isolate* isolate = v8::Isolate::GetCurrent();
    if (!isolate) return false;
    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: START | Extension: %s | Generation: %d | ModulePath: %s",
                         m_extensionId.c_str(), m_generationId, modulePath.c_str());
    const std::string entryPath = ResolveModulePath(modulePath, modulePath);
    const std::string targetPath = entryPath.empty() ? modulePath : entryPath;
    v8::Local<v8::Module> module;
    if (!CompileModule(context, targetPath, false).ToLocal(&module)) {
        return false;
    }

    v8::TryCatch tc(isolate);
    if (module->InstantiateModule(context, ResolveModuleCallback).IsNothing()) {
        if (tc.HasTerminated()) {
            isolate->CancelTerminateExecution();
            DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
            return false;
        }
        const std::string errText = FormatException(isolate, context, tc);
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: ERROR | Extension: %s | Generation: %d | ModuleInstantiateError: %s",
                             m_extensionId.c_str(), m_generationId, errText.c_str());
        LOGE("Module instantiate failed %s: %s", targetPath.c_str(), errText.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Module instantiate error in ") + targetPath + ": " + errText);
        return false;
    }

    v8::Local<v8::Value> value;
    if (!module->Evaluate(context).ToLocal(&value)) {
        if (tc.HasTerminated()) {
            isolate->CancelTerminateExecution();
            DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
            return false;
        }
        const std::string errText = FormatException(isolate, context, tc);
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: ERROR | Extension: %s | Generation: %d | ModuleEvaluateError: %s",
                             m_extensionId.c_str(), m_generationId, errText.c_str());
        LOGE("Module evaluate failed %s: %s", targetPath.c_str(), errText.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Module evaluate error in ") + targetPath + ": " + errText);
        return false;
    }
    isolate->PerformMicrotaskCheckpoint();
    V8EngineRuntime::PumpMessageLoop(isolate);

    if (module->GetStatus() == v8::Module::kErrored) {
        v8::String::Utf8Value err(isolate, module->GetException());
        const std::string errText = *err ? *err : "Module evaluation rejected";
        LOG_CRASH_BOUNDARY_E("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: ERROR | Extension: %s | Generation: %d | ModuleEvaluateRejected: %s",
                             m_extensionId.c_str(), m_generationId, errText.c_str());
        LOGE("Module errored after microtask checkpoint %s: %s", targetPath.c_str(), errText.c_str());
        DispatchWorkerError(m_extensionId, m_generationId, std::string("Module evaluate error in ") + targetPath + ": " + errText);
        return false;
    }
    if (!value.IsEmpty() && value->IsPromise()) {
        v8::Local<v8::Promise> evalPromise = value.As<v8::Promise>();
        if (evalPromise->State() == v8::Promise::kRejected) {
            evalPromise->MarkAsHandled();
            v8::String::Utf8Value err(isolate, evalPromise->Result());
            const std::string errText = *err ? *err : "Top-level await rejected";
            LOGE("Module top-level await rejected %s: %s", targetPath.c_str(), errText.c_str());
            DispatchWorkerError(m_extensionId, m_generationId, std::string("Module top-level await error in ") + targetPath + ": " + errText);
            return false;
        }
    }

    LOG_CRASH_BOUNDARY_I("[CRASH_BOUNDARY] Stage: worker script compilation/evaluation | Status: SUCCESS | Extension: %s | Generation: %d | ModulePath: %s",
                         m_extensionId.c_str(), m_generationId, targetPath.c_str());
    return true;
}


bool V8ExtensionContext::SetGlobalFunction(v8::Local<v8::Context> context, const char* name, v8::FunctionCallback callback) {
    v8::Isolate* isolate = v8::Isolate::GetCurrent();
    v8::Local<v8::String> key;
    if (!v8::String::NewFromUtf8(isolate, name, v8::NewStringType::kNormal).ToLocal(&key)) return false;
    auto tpl = v8::FunctionTemplate::New(isolate, callback);
    v8::Local<v8::Function> fn;
    if (!tpl->GetFunction(context).ToLocal(&fn)) return false;
    return context->Global()->Set(context, key, fn).FromMaybe(false);
}

bool V8ExtensionContext::InstallHostBindings(v8::Local<v8::Context> context) {
    return SetGlobalFunction(context, "__orionNativeHostBridge", HostApiCallback) &&
           SetGlobalFunction(context, "__orionNativeConsole", ConsoleCallback) &&
           SetGlobalFunction(context, "__orionNativeSetTimer", SetTimerCallback) &&
           SetGlobalFunction(context, "__orionNativeClearTimer", ClearTimerCallback) &&
           SetGlobalFunction(context, "__orionNativeImportScripts", ImportScriptsCallback) &&
           SetGlobalFunction(context, "__orionNativeUtf8Encode", Utf8EncodeCallback) &&
           SetGlobalFunction(context, "__orionNativeUtf8Decode", Utf8DecodeCallback);
}

void V8ExtensionContext::HostApiCallback(const v8::FunctionCallbackInfo<v8::Value>& args) {
    v8::Isolate* isolate = args.GetIsolate();
    if (!isolate) return;
    v8::HandleScope scope(isolate);
    auto context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return;
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self || args.Length() < 3) return;
    const std::string extId = self->m_extensionId;
    const int genId = self->m_generationId;
    v8::String::Utf8Value api(isolate, args[0]);
    v8::String::Utf8Value requestId(isolate, args[1]);
    v8::String::Utf8Value payload(isolate, args[2]);
    const std::string apiStr = *api ? *api : "";
    const std::string reqStr = *requestId ? *requestId : "";
    const std::string payloadStr = *payload ? *payload : "{}";

    const auto outcome = KiwiExtensionApiDispatcher::Dispatch(
        extId, genId, apiStr, reqStr, payloadStr);
    if (outcome.handledLocally) {
        self->ResolveHostCall(reqStr, outcome.resultJson, outcome.errorMessage, false);
        return;
    }

    DispatchHostApiCall(extId, genId, apiStr, reqStr, payloadStr);
}

void V8ExtensionContext::ConsoleCallback(const v8::FunctionCallbackInfo<v8::Value>& args) {
    v8::Isolate* isolate = args.GetIsolate();
    if (!isolate) return;
    v8::HandleScope scope(isolate);
    auto context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return;
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self || args.Length() < 2) return;
    const std::string extId = self->m_extensionId;
    const int genId = self->m_generationId;
    v8::String::Utf8Value level(isolate, args[0]);
    v8::String::Utf8Value message(isolate, args[1]);
    DispatchConsoleLog(extId, genId,
                       *level ? *level : "log", *message ? *message : "");
}

void V8ExtensionContext::SetTimerCallback(const v8::FunctionCallbackInfo<v8::Value>& args) {
    v8::Isolate* isolate = args.GetIsolate();
    if (!isolate) return;
    v8::HandleScope scope(isolate);
    auto context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return;
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self || args.Length() < 3) return;
    const std::string extId = self->m_extensionId;
    const int genId = self->m_generationId;
    const bool interval = args[0]->BooleanValue(isolate);
    const int delay = args[1]->Int32Value(context).FromMaybe(0);
    const int timerId = args[2]->Int32Value(context).FromMaybe(0);
    std::string payload = std::string("{\"args\":[") +
        (interval ? "true" : "false") + "," + std::to_string(std::max(0, delay)) + "," + std::to_string(timerId) + "]}";
    DispatchHostApiCall(extId, genId, "runtime.setTimer",
                        "native_timer_" + std::to_string(timerId), payload);
}

void V8ExtensionContext::ClearTimerCallback(const v8::FunctionCallbackInfo<v8::Value>& args) {
    v8::Isolate* isolate = args.GetIsolate();
    if (!isolate) return;
    v8::HandleScope scope(isolate);
    auto context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return;
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self || args.Length() < 1) return;
    const std::string extId = self->m_extensionId;
    const int genId = self->m_generationId;
    const int timerId = args[0]->Int32Value(context).FromMaybe(0);
    std::string payload = std::string("{\"args\":[") + std::to_string(timerId) + "]}";
    DispatchHostApiCall(extId, genId, "runtime.clearTimer",
                        "native_clear_timer_" + std::to_string(timerId), payload);
}

void V8ExtensionContext::ImportScriptsCallback(const v8::FunctionCallbackInfo<v8::Value>& args) {
    v8::Isolate* isolate = args.GetIsolate();
    if (!isolate) return;
    v8::HandleScope scope(isolate);
    auto context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return;
    auto* self = static_cast<V8ExtensionContext*>(
        context->GetAlignedPointerFromEmbedderData(0, v8::kEmbedderDataTypeTagDefault));
    if (!self) {
        isolate->ThrowException(v8::Exception::Error(
            v8::String::NewFromUtf8Literal(isolate, "Native V8 worker context is unavailable")));
        return;
    }

    std::vector<std::string> urls;
    urls.reserve(static_cast<size_t>(args.Length()));
    for (int i = 0; i < args.Length(); ++i) {
        if (!args[i]->IsString()) {
            isolate->ThrowException(v8::Exception::TypeError(
                v8::String::NewFromUtf8Literal(isolate, "importScripts(): URL must be a string")));
            return;
        }
        v8::String::Utf8Value url(isolate, args[i]);
        if (!*url) {
            isolate->ThrowException(v8::Exception::TypeError(
                v8::String::NewFromUtf8Literal(isolate, "importScripts(): invalid URL")));
            return;
        }
        urls.emplace_back(*url);
    }

    if (!self->ImportScriptsSync(urls)) return;
    args.GetReturnValue().Set(v8::Undefined(isolate));
}

void V8ExtensionContext::Utf8EncodeCallback(const v8::FunctionCallbackInfo<v8::Value>& args) {
    v8::Isolate* isolate = args.GetIsolate();
    if (!isolate) return;
    v8::HandleScope scope(isolate);
    v8::Local<v8::Context> context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return;

    v8::Local<v8::String> str;
    if (args.Length() < 1 || args[0]->IsUndefined()) {
        str = v8::String::Empty(isolate);
    } else if (!args[0]->ToString(context).ToLocal(&str)) {
        return;
    }

    const size_t utf8Len = str->Utf8LengthV2(isolate);
    v8::Local<v8::ArrayBuffer> buffer;
    if (!v8::ArrayBuffer::MaybeNew(isolate, utf8Len).ToLocal(&buffer)) {
        isolate->ThrowException(v8::Exception::RangeError(
            v8::String::NewFromUtf8Literal(isolate, "TextEncoder out of memory")));
        return;
    }
    if (utf8Len > 0) {
        auto store = buffer->GetBackingStore();
        if (store && store->Data()) {
            str->WriteUtf8V2(
                isolate,
                static_cast<char*>(store->Data()),
                utf8Len,
                v8::String::WriteFlags::kReplaceInvalidUtf8);
        }
    }
    args.GetReturnValue().Set(v8::Uint8Array::New(buffer, 0, utf8Len));
}

static bool IsValidUtf8Bytes(const uint8_t* data, size_t len) {
    size_t i = 0;
    while (i < len) {
        const uint8_t b0 = data[i];
        if (b0 < 0x80) {
            ++i;
            continue;
        }
        if ((b0 & 0xE0) == 0xC0) {
            if (i + 1 >= len) return false;
            const uint8_t b1 = data[i + 1];
            if ((b1 & 0xC0) != 0x80 || b0 < 0xC2) return false;
            i += 2;
        } else if ((b0 & 0xF0) == 0xE0) {
            if (i + 2 >= len) return false;
            const uint8_t b1 = data[i + 1];
            const uint8_t b2 = data[i + 2];
            if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80) return false;
            const uint32_t cp = ((b0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F);
            if (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF)) return false;
            i += 3;
        } else if ((b0 & 0xF8) == 0xF0) {
            if (i + 3 >= len) return false;
            const uint8_t b1 = data[i + 1];
            const uint8_t b2 = data[i + 2];
            const uint8_t b3 = data[i + 3];
            if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) return false;
            const uint32_t cp = ((b0 & 0x07) << 18) | ((b1 & 0x3F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F);
            if (cp < 0x10000 || cp > 0x10FFFF) return false;
            i += 4;
        } else {
            return false;
        }
    }
    return true;
}

void V8ExtensionContext::Utf8DecodeCallback(const v8::FunctionCallbackInfo<v8::Value>& args) {
    v8::Isolate* isolate = args.GetIsolate();
    if (!isolate) return;
    v8::HandleScope scope(isolate);
    v8::Local<v8::Context> context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return;

    if (args.Length() < 1 || args[0]->IsUndefined() || args[0]->IsNull()) {
        args.GetReturnValue().Set(v8::String::Empty(isolate));
        return;
    }

    const bool fatal = args.Length() >= 2 && args[1]->BooleanValue(isolate);
    const bool ignoreBOM = args.Length() >= 3 && args[2]->BooleanValue(isolate);

    std::vector<uint8_t> copied;
    const uint8_t* ptr = nullptr;
    size_t len = 0;

    if (args[0]->IsArrayBufferView()) {
        v8::Local<v8::ArrayBufferView> view = args[0].As<v8::ArrayBufferView>();
        len = view->ByteLength();
        if (len > 0) {
            copied.resize(len);
            view->CopyContents(copied.data(), len);
            ptr = copied.data();
        }
    } else if (args[0]->IsArrayBuffer()) {
        v8::Local<v8::ArrayBuffer> ab = args[0].As<v8::ArrayBuffer>();
        len = ab->ByteLength();
        auto store = ab->GetBackingStore();
        if (store && store->Data()) {
            ptr = static_cast<const uint8_t*>(store->Data());
        }
    } else {
        isolate->ThrowException(v8::Exception::TypeError(
            v8::String::NewFromUtf8Literal(isolate, "TextDecoder.decode: argument is not a BufferSource")));
        return;
    }

    if (len == 0 || !ptr) {
        args.GetReturnValue().Set(v8::String::Empty(isolate));
        return;
    }

    if (fatal && !IsValidUtf8Bytes(ptr, len)) {
        isolate->ThrowException(v8::Exception::TypeError(
            v8::String::NewFromUtf8Literal(isolate, "The encoded data was not valid for encoding utf-8")));
        return;
    }

    size_t offset = 0;
    if (!ignoreBOM && len >= 3 && ptr[0] == 0xEF && ptr[1] == 0xBB && ptr[2] == 0xBF) {
        offset = 3;
    }
    const size_t outLen = len - offset;
    if (outLen == 0) {
        args.GetReturnValue().Set(v8::String::Empty(isolate));
        return;
    }
    v8::Local<v8::String> outStr;
    if (!v8::String::NewFromUtf8(
            isolate,
            reinterpret_cast<const char*>(ptr + offset),
            v8::NewStringType::kNormal,
            static_cast<int>(outLen)).ToLocal(&outStr)) {
        isolate->ThrowException(v8::Exception::RangeError(
            v8::String::NewFromUtf8Literal(isolate, "Decoded UTF-8 string exceeds V8 length limit")));
        return;
    }
    args.GetReturnValue().Set(outStr);
}

bool V8ExtensionContext::FireTimer(int timerId) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    if (!m_isolate || m_context.IsEmpty()) return false;
    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    v8::HandleScope handle_scope(m_isolate);
    auto context = v8::Local<v8::Context>::New(m_isolate, m_context);
    v8::Context::Scope context_scope(context);
    v8::TryCatch try_catch(m_isolate);
    v8::Local<v8::String> name = v8::String::NewFromUtf8Literal(m_isolate, "__orionFireTimer");
    v8::Local<v8::Value> value;
    if (!context->Global()->Get(context, name).ToLocal(&value) || !value->IsFunction()) return false;
    auto arg = v8::Integer::New(m_isolate, timerId);
    v8::Local<v8::Value> argv[1] = { arg };
    if (v8::Local<v8::Function>::Cast(value)->Call(context, context->Global(), 1, argv).IsEmpty()) {
        if (try_catch.HasTerminated()) {
            m_isolate->CancelTerminateExecution();
            DispatchWorkerError(m_extensionId, m_generationId, "V8_EXECUTION_TERMINATED");
            return false;
        }
        if (try_catch.HasCaught()) {
            v8::String::Utf8Value err(m_isolate, try_catch.Exception());
            LOGE("Timer callback exception in %s: %s", m_extensionId.c_str(), *err ? *err : "unknown");
        }
        return true;
    }
    m_isolate->PerformMicrotaskCheckpoint();
    V8EngineRuntime::PumpMessageLoop(m_isolate);
    return true;
}

bool V8ExtensionContext::NotifyLowMemory() {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    if (!m_isolate || m_context.IsEmpty()) return false;
    v8::Locker locker(m_isolate);
    v8::Isolate::Scope isolate_scope(m_isolate);
    m_isolate->LowMemoryNotification();
    V8EngineRuntime::PumpMessageLoop(m_isolate);
    return true;
}

#else
bool V8ExtensionContext::Initialize(void* isolate, const std::string& scriptPath, const std::string& bootstrapScript, const std::string& moduleSourcesBlob, const std::string& extensionRootPath) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    (void)moduleSourcesBlob;
    m_isolate = isolate;
    m_scriptPath = scriptPath;
    m_bootstrapScript = bootstrapScript;
    m_extensionRootPath = extensionRootPath;
    return m_isolate != nullptr && !m_extensionRootPath.empty();
}

bool V8ExtensionContext::ExecuteScript(const std::string& scriptContent) {
    return ExecuteScriptWithResult(scriptContent, nullptr);
}

bool V8ExtensionContext::ExecuteScriptFile(const std::string& relativePath) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    (void)relativePath;
    return m_isolate != nullptr && !m_extensionRootPath.empty();
}

bool V8ExtensionContext::ExecuteScriptWithResult(const std::string& scriptContent, std::string* resultJson) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    (void)scriptContent;
    if (!m_isolate) return false;
    if (resultJson) *resultJson = "null";
    return true;
}

bool V8ExtensionContext::ImportScriptsSync(const std::vector<std::string>& scriptUrls) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    (void)scriptUrls;
    return m_isolate != nullptr && !m_isModule;
}

size_t V8ExtensionContext::GetHeapAllocated() {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    return 0;
}

bool V8ExtensionContext::DispatchEvent(const std::string& eventName, const std::string& payloadJson) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    (void)eventName;
    (void)payloadJson;
    if (!m_isolate) return false;
    return true;
}

void V8ExtensionContext::ResolveHostCall(const std::string& requestId, const std::string& resultJson, const std::string& errorMsg, bool pumpMicrotasks) {
    std::lock_guard<std::recursive_mutex> lock(m_mutex);
    auto it = m_pendingCalls.find(requestId);
    if (it != m_pendingCalls.end()) {
        if (it->second.callback) {
            it->second.callback(resultJson, errorMsg);
        }
        m_pendingCalls.erase(it);
    }
}

bool V8ExtensionContext::FireTimer(int timerId) {
    (void)timerId;
    return false;
}

bool V8ExtensionContext::NotifyLowMemory() {
    return m_isolate != nullptr;
}
#endif

} // namespace orion::v8runtime
