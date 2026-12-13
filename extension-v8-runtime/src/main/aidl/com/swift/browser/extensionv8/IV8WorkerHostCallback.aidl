package com.swift.browser.extensionv8;

interface IV8WorkerHostCallback {
    oneway void onWorkerStartupResult(String extensionId, int generationId, boolean success, String errorMsg);
    oneway void onEventResult(String extensionId, int generationId, String eventId, boolean success);
    oneway void onHostApiCall(String extensionId, int generationId, String apiName, String requestId, String payloadOrPath, boolean isFilePath);
    oneway void onWorkerCrash(String extensionId, int generationId, String reason);
    oneway void onConsoleLog(String extensionId, int generationId, String level, String message);
}
