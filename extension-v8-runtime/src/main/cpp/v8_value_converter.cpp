#include "v8_value_converter.h"
#include <unordered_map>
#include <vector>

namespace orion::v8bridge {
namespace {
constexpr int kMaxNormalizeDepth = 32;
constexpr uint32_t kMaxCollectionItems = 4096;

std::string JsonString(v8::Isolate* isolate, v8::Local<v8::Value> value) {
    v8::String::Utf8Value utf8(isolate, value);
    return *utf8 ? *utf8 : "";
}

bool ContainsObject(const std::unordered_map<int, std::vector<v8::Local<v8::Object>>>& seen,
                    int identityHash,
                    v8::Local<v8::Object> target) {
    auto it = seen.find(identityHash);
    if (it == seen.end()) return false;
    for (const auto& candidate : it->second) {
        if (candidate->StrictEquals(target)) {
            return true;
        }
    }
    return false;
}

v8::Local<v8::Value> Normalize(
    v8::Isolate* isolate,
    v8::Local<v8::Context> context,
    v8::Local<v8::Value> value,
    std::unordered_map<int, std::vector<v8::Local<v8::Object>>>& seen,
    int depth) {
    if (value.IsEmpty() || value->IsUndefined() || value->IsNull()) return v8::Null(isolate);
    if (value->IsString() || value->IsBoolean() || value->IsNumber()) return value;
    if (value->IsBigInt()) {
        v8::Local<v8::String> bigIntStr;
        if (v8::String::NewFromUtf8(isolate, JsonString(isolate, value).c_str()).ToLocal(&bigIntStr)) {
            return bigIntStr;
        }
        return v8::Null(isolate);
    }
    if (value->IsDate() || value->IsRegExp()) return value;
    if (value->IsFunction() || !value->IsObject()) return v8::Null(isolate);
    if (depth >= kMaxNormalizeDepth) {
        return v8::String::NewFromUtf8Literal(isolate, "[MaxDepth]");
    }

    v8::EscapableHandleScope scope(isolate);
    auto object = value.As<v8::Object>();
    const int identityHash = object->GetIdentityHash();
    if (ContainsObject(seen, identityHash, object)) {
        return scope.Escape(v8::String::NewFromUtf8Literal(isolate, "[Circular]"));
    }

    auto& bucket = seen[identityHash];
    bucket.push_back(object);

    v8::Local<v8::Value> normalized;
    if (value->IsArray()) {
        auto array = value.As<v8::Array>();
        const uint32_t len = std::min(array->Length(), kMaxCollectionItems);
        auto out = v8::Array::New(isolate, static_cast<int>(len));
        for (uint32_t i = 0; i < len; ++i) {
            v8::Local<v8::Value> item;
            if (array->Get(context, i).ToLocal(&item)) {
                out->Set(context, i, Normalize(isolate, context, item, seen, depth + 1)).FromMaybe(false);
            }
        }
        normalized = out;
    } else {
        auto out = v8::Object::New(isolate);
        v8::Local<v8::Array> names;
        if (object->GetOwnPropertyNames(context).ToLocal(&names)) {
            const uint32_t count = std::min(names->Length(), kMaxCollectionItems);
            for (uint32_t i = 0; i < count; ++i) {
                v8::Local<v8::Value> key;
                if (!names->Get(context, i).ToLocal(&key)) continue;
                v8::Local<v8::Value> item;
                if (!object->Get(context, key).ToLocal(&item)) continue;
                out->Set(context, key, Normalize(isolate, context, item, seen, depth + 1)).FromMaybe(false);
            }
        }
        normalized = out;
    }

    if (!bucket.empty()) {
        bucket.pop_back();
    }
    return scope.Escape(normalized);
}
} // namespace

std::string ValueToJson(v8::Isolate* isolate, v8::Local<v8::Value> value) {
    if (!isolate) return "null";
    v8::HandleScope handle_scope(isolate);
    auto context = isolate->GetCurrentContext();
    if (context.IsEmpty()) return "null";

    // Fast path: let V8's native JSON::Stringify serialize acyclic objects directly.
    {
        v8::TryCatch fastTryCatch(isolate);
        v8::Local<v8::String> directJson;
        if (!value.IsEmpty() && !value->IsUndefined() &&
            v8::JSON::Stringify(context, value).ToLocal(&directJson) &&
            !fastTryCatch.HasCaught()) {
            return JsonString(isolate, directJson);
        }
    }

    // Fallback for circular objects, BigInts, or custom getters: bounded identity-checked normalizer.
    v8::TryCatch fallbackTryCatch(isolate);
    std::unordered_map<int, std::vector<v8::Local<v8::Object>>> seen;
    auto normalized = Normalize(isolate, context, value, seen, 0);
    v8::Local<v8::String> jsonStr;
    if (!v8::JSON::Stringify(context, normalized).ToLocal(&jsonStr)) return "null";
    return JsonString(isolate, jsonStr);
}

v8::Local<v8::Value> JsonToValue(v8::Isolate* isolate, v8::Local<v8::Context> context, const std::string& json, bool* parseOk) {
    v8::EscapableHandleScope scope(isolate);
    v8::TryCatch try_catch(isolate);
    v8::Local<v8::String> source;
    if (!v8::String::NewFromUtf8(isolate, json.c_str()).ToLocal(&source)) {
        try_catch.Reset();
        if (parseOk) *parseOk = false;
        return scope.Escape(v8::Null(isolate));
    }
    v8::Local<v8::Value> parsed;
    if (!v8::JSON::Parse(context, source).ToLocal(&parsed) || try_catch.HasCaught()) {
        try_catch.Reset();
        if (parseOk) *parseOk = false;
        return scope.Escape(v8::Null(isolate));
    }
    if (parseOk) *parseOk = true;
    return scope.Escape(parsed);
}
} // namespace orion::v8bridge
