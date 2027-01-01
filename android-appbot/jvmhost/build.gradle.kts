// A plain-JVM host of the phone's MCP gate: the SAME McpActionGate / McpSessionIds / McpGateStage sources the app compiles, behind HTTP 127.0.0.1 /mcp,
// so CI proves the on-load and intent locks (and the item 13 replay) in a fast job BEFORE the emulator job. No Android plugin, no Android types.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

dependencies {
    implementation("org.json:json:20240303")
}

// Shared source set: copy exactly these app files (they must stay free of Android imports) and compile them here.
val sharedFromApp = listOf("McpActionGate.kt", "GhCommentRule.kt", "GhPrBodyRule.kt", "GhShape.kt", "McpSessionIds.kt", "CallerScope.kt", "McpGateStage.kt", "AiPairing.kt", "ClientRegistry.kt", "HarnessVerdict.kt",
    "McpSessionRecorder.kt", "SkillReceiptLog.kt", "SessionLog.kt", "SessionExport.kt", "SessionPull.kt", "AiNotificationCore.kt", "GitHubWatchRegistry.kt", "AiMailbox.kt", "AiWake.kt", "NoticeFollow.kt", "ChatWakeRule.kt", "LocalAiTools.kt",
    "OutputBudget.kt", "ParityTable.kt", "BackgroundTasks.kt", "AgentDispatch.kt", "AgentUsage.kt", "AgentCliNotices.kt", "CodeRouter.kt", "NotificationEventGate.kt", "McpArgs.kt", "RequiredSkills.kt", "GateReceipts.kt", "McpBackend.kt", "McpDispatcher.kt", "ActivityCardCore.kt", "ActivityRecorder.kt", "ActivityNotice.kt", "BrowserTabState.kt", "BrowserLensCore.kt", "BrowserLensLease.kt", "McpIsolatedDiagnostic.kt", "OwnerWriteConsent.kt", "ScreenSecret.kt",
    "FlowFormat.kt", "FlowBook.kt", "FlowRunner.kt", "FlowSteps.kt", "FlowDispatch.kt", "PhoneSteps.kt", "WkadbPolicy.kt", "WkadbGuestHost.kt", "PcmProbePolicy.kt", "ui/UiSlotHost.kt", "wkweb/WkwebHost.kt")
val sharedSources = tasks.register<Sync>("sharedAppSources") {
    from("../app/src/main/java/kr/kivilab/appbot") { include(sharedFromApp) }
    into(layout.buildDirectory.dir("shared-kotlin"))
}
kotlin.sourceSets.getByName("main").kotlin.srcDir(sharedSources)
tasks.named("compileKotlin") { dependsOn(sharedSources) }

application {
    mainClass.set("kr.kivilab.appbot.jvmhost.HostMainKt")
}
