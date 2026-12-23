package io.muzimi.studio.shared

enum class StudioPlatform(val displayName: String) {
    Android("Android"),
    Desktop("Windows"),
}

enum class ConnectionMode {
    Offline,
    Online,
}

enum class BootstrapSection(val title: String, val caption: String) {
    Review("审核台", "草稿审阅与发布前预检"),
    Library("贴纸库", "贴纸包、排序与标签整理"),
    Workbench("工作台", "生产流程与阶段任务"),
    Jobs("任务", "异步任务进度与恢复"),
}

data class BootstrapSnapshot(
    val appName: String,
    val platform: StudioPlatform,
    val platformLabel: String,
    val connection: ConnectionMode,
    val phaseLabel: String,
    val sections: List<BootstrapSection>,
    val remoteWritesAllowed: Boolean,
    val credentialsStored: Boolean,
) {
    val isOffline: Boolean get() = connection == ConnectionMode.Offline
}

object StudioBootstrap {
    const val APP_NAME: String = "Muzimi2 Studio"
    const val PHASE_LABEL: String = "Phase 1 · 双端工程骨架"

    val plannedSections: List<BootstrapSection> = listOf(
        BootstrapSection.Review,
        BootstrapSection.Library,
        BootstrapSection.Workbench,
        BootstrapSection.Jobs,
    )

    fun offline(platform: StudioPlatform): BootstrapSnapshot = BootstrapSnapshot(
        appName = APP_NAME,
        platform = platform,
        platformLabel = platform.displayName,
        connection = ConnectionMode.Offline,
        phaseLabel = PHASE_LABEL,
        sections = plannedSections,
        remoteWritesAllowed = false,
        credentialsStored = false,
    )
}

object BootstrapContract {
    private val expectedSections = listOf("审核台", "贴纸库", "工作台", "任务")

    fun violations(snapshot: BootstrapSnapshot): List<String> = buildList {
        if (snapshot.appName != StudioBootstrap.APP_NAME) {
            add("appName must be ${StudioBootstrap.APP_NAME}")
        }
        if (!snapshot.isOffline) {
            add("Phase 1 bootstrap must remain offline")
        }
        if (snapshot.remoteWritesAllowed) {
            add("remote writes must stay disabled")
        }
        if (snapshot.credentialsStored) {
            add("credentials must not be stored during Phase 1")
        }
        if (snapshot.sections.map { it.title } != expectedSections) {
            add("planned sections must be $expectedSections")
        }
        if (snapshot.platformLabel != snapshot.platform.displayName) {
            add("platform label must match platform")
        }
        if (snapshot.phaseLabel.isBlank()) {
            add("phase label must not be blank")
        }
    }

    fun isValid(snapshot: BootstrapSnapshot): Boolean = violations(snapshot).isEmpty()
}
