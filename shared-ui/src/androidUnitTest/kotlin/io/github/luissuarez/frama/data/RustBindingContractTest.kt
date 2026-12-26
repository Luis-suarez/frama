package io.github.luissuarez.frama.data

import io.github.luissuarez.frama.domain.EmbyRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Contract regression test ensuring RustEmbyRepository explicitly overrides every
 * EmbyRepository contract method and that generated UniFFI types match our Kotlin adapter.
 */
class RustBindingContractTest {

    @Test
    fun rustEmbyRepositoryExplicitlyOverridesEveryEmbyRepositoryMethod() {
        val repoClass = RustEmbyRepository::class.java
        val interfaceMethods = EmbyRepository::class.java.declaredMethods
            .filter { !it.isSynthetic && !it.isBridge }
        assertTrue(interfaceMethods.isNotEmpty(), "EmbyRepository contract must expose methods")

        val declaredSignatures = repoClass.declaredMethods
            .filter { !it.isSynthetic && !it.isBridge }
            .map { it.name to it.parameterTypes.toList() }
            .toSet()

        val missing = interfaceMethods.filter { ifaceMethod ->
            (ifaceMethod.name to ifaceMethod.parameterTypes.toList()) !in declaredSignatures
        }
        assertTrue(
            missing.isEmpty(),
            "RustEmbyRepository must explicitly override every EmbyRepository method (missing: ${missing.map { it.name }})",
        )
        assertTrue(EmbyRepository::class.java.isAssignableFrom(repoClass))
    }

    @Test
    fun uniffiGeneratedTypesExposeExpectedV022Contracts() {
        val backendCaps = uniffi.emby_core.BackendCapabilities::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("supportsFavoriteToggle" in backendCaps)
        assertTrue("supportsPinAuth" in backendCaps)
        assertTrue("supportsChaptersSkip" in backendCaps)
        assertTrue("supportsRemoteSubtitleSearch" in backendCaps)

        val userProfileFields = uniffi.emby_core.UserProfile::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("id" in userProfileFields)
        assertTrue("name" in userProfileFields)
        assertTrue("isActive" in userProfileFields)

        val importReportFields = uniffi.emby_core.ConfigImportReport::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("sourceProfileName" in importReportFields)
        assertTrue("preferencesApplied" in importReportFields)
        assertTrue("mergedRouteCount" in importReportFields)
        assertTrue("pendingServers" in importReportFields)

        val playbackPlanFields = uniffi.emby_core.PlaybackPlan::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("clientSessionId" in playbackPlanFields, "Generated PlaybackPlan must carry core-issued clientSessionId")
        assertTrue("serverId" in playbackPlanFields, "Generated PlaybackPlan must bind serverId for session isolation")
        assertTrue("authContext" in playbackPlanFields, "Generated PlaybackPlan must synchronously carry bound authContext")
        assertTrue("customIntroEndMs" in playbackPlanFields, "Generated PlaybackPlan must carry customIntroEndMs")
        assertTrue("customOutroDurationMs" in playbackPlanFields, "Generated PlaybackPlan must carry customOutroDurationMs")
        assertTrue("chapterIntroStartMs" in playbackPlanFields, "Generated PlaybackPlan must carry chapterIntroStartMs")
        assertTrue("chapterIntroEndMs" in playbackPlanFields, "Generated PlaybackPlan must carry chapterIntroEndMs")
        assertTrue("chapterOutroStartMs" in playbackPlanFields, "Generated PlaybackPlan must carry chapterOutroStartMs")
        assertTrue("relayStreamUrl" in playbackPlanFields, "Generated PlaybackPlan must carry relayStreamUrl")

        val extSubFields = uniffi.emby_core.ExternalSubtitleTrack::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("relayUrl" in extSubFields, "Generated ExternalSubtitleTrack must carry relayUrl")

        val remoteSubFields = uniffi.emby_core.RemoteSubtitleCandidate::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("id" in remoteSubFields)
        assertTrue("name" in remoteSubFields)
        assertTrue("isHashMatch" in remoteSubFields)

        val appPrefFields = uniffi.emby_core.AppPreferences::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("enableAssLibass" in appPrefFields, "Generated AppPreferences must carry enableAssLibass")
        assertTrue("enableLocalMediaRelay" in appPrefFields, "Generated AppPreferences must carry enableLocalMediaRelay")
        assertTrue("enableAutoFrameRate" in appPrefFields, "Generated AppPreferences must carry enableAutoFrameRate")
        assertTrue("autoCheckUpdate" in appPrefFields, "Generated AppPreferences must carry autoCheckUpdate")

        val updateInfoFields = uniffi.emby_core.AppUpdateInfo::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("isDismissed" in updateInfoFields, "Generated AppUpdateInfo must carry isDismissed")

        val diagSummaryFields = uniffi.emby_core.PlaybackDiagnosticsSummary::class.java.declaredFields
            .map { it.name }
            .toSet()
        assertTrue("totalSamples" in diagSummaryFields)
        assertTrue("libmpvThreshold" in diagSummaryFields)
        assertTrue("thresholdReached" in diagSummaryFields)
        assertTrue("buckets" in diagSummaryFields)
        assertTrue("recentSamples" in diagSummaryFields)

        val playbackEventFields = uniffi.emby_core.PlaybackEventInput::class.java.declaredFields.map { it.name }.toSet()
        assertTrue("clientSessionId" in playbackEventFields, "Generated PlaybackEventInput must forward clientSessionId")
        assertTrue("serverId" in playbackEventFields, "Generated PlaybackEventInput must forward bound serverId")

        val embyCoreMethods = uniffi.emby_core.EmbyCore::class.java.methods
            .map { it.name.substringBefore('-') }
            .toSet()
        for (expected in listOf(
            "listProfiles",
            "createProfile",
            "switchProfile",
            "deleteProfile",
            "exportEncryptedConfig",
            "importEncryptedConfig",
            "saveSeriesSkipPreference",
            "searchRemoteSubtitles",
            "downloadRemoteSubtitle",
            "revokePlaybackRelay",
            "recordPlaybackFailureSample",
            "getPlaybackDiagnosticsSummary",
            "clearPlaybackFailureSamples",
            "checkAppUpdateAuto",
            "dismissAppUpdate",
        )) {
            assertTrue(expected in embyCoreMethods, "Generated uniffi.emby_core.EmbyCore missing $expected")
        }
        assertEquals("uniffi.emby_core.EmbyCore", uniffi.emby_core.EmbyCore::class.java.name)
        val companionMethods = uniffi.emby_core.EmbyCore.Companion::class.java.methods
            .map { it.name }
            .toSet()
        assertTrue(
            "newWithCredentialKey" in companionMethods,
            "Generated uniffi.emby_core.EmbyCore.Companion must expose newWithCredentialKey",
        )
        assertTrue(
            "newWithManagedCredentialKey" in companionMethods,
            "Generated uniffi.emby_core.EmbyCore.Companion must expose newWithManagedCredentialKey",
        )
    }
}
