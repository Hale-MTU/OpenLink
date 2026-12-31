package tech.mmarca.openlink.client

import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import tech.mmarca.openlink.IOpenLinkHost
import tech.mmarca.openlink.IOpenLinkListener
import tech.mmarca.openlink.OpenLink
import tech.mmarca.openlink.OpenLinkConnection
import tech.mmarca.openlink.OpenLinkDevice
import tech.mmarca.openlink.OpenLinkDeviceKind
import tech.mmarca.openlink.OpenLinkEcgRecording
import tech.mmarca.openlink.OpenLinkElevationTile
import tech.mmarca.openlink.OpenLinkElevationTiles
import tech.mmarca.openlink.OpenLinkHello
import tech.mmarca.openlink.OpenLinkIntegration
import tech.mmarca.openlink.OpenLinkLiveBatch
import tech.mmarca.openlink.OpenLinkLiveSubscription
import tech.mmarca.openlink.OpenLinkProfile
import tech.mmarca.openlink.OpenLinkRecordingMode
import tech.mmarca.openlink.OpenLinkRecordingPhase
import tech.mmarca.openlink.OpenLinkRecordingRequest
import tech.mmarca.openlink.OpenLinkRecordingState
import tech.mmarca.openlink.OpenLinkRunDynamics
import tech.mmarca.openlink.OpenLinkSample
import tech.mmarca.openlink.OpenLinkSampleType
import tech.mmarca.openlink.OpenLinkSigners
import tech.mmarca.openlink.OpenLinkSetting
import tech.mmarca.openlink.OpenLinkSettingKeys
import tech.mmarca.openlink.OpenLinkSettings
import tech.mmarca.openlink.OpenLinkState
import tech.mmarca.openlink.OpenLinkTrust
import tech.mmarca.openlink.OpenLinkRecordingProgress

@OptIn(ExperimentalCoroutinesApi::class)
class OpenLinkClientCoreTest {

    private class FakeHost(var state: OpenLinkState) : IOpenLinkHost {
        val calls = mutableListOf<String>()
        var hostDevices = mutableListOf(
            OpenLinkDevice("w1", "Venu", OpenLinkDeviceKind.WATCH, OpenLinkIntegration.GARMIN, OpenLinkConnection.CONNECTED, batteryPercent = 80),
        )
        var hostProfile = OpenLinkProfile(birthYear = 1990, updatedAtMillis = 5)
        override fun hello(hello: OpenLinkHello?): OpenLinkState { calls += "hello:${hello?.requestedCapabilities?.sorted()}"; return state }
        override fun setListener(listener: IOpenLinkListener?) { calls += if (listener == null) "clear" else "listener" }
        override fun setProfile(profile: OpenLinkProfile?) { calls += "setProfile:${profile?.birthYear}" }
        override fun getProfile(): OpenLinkProfile = hostProfile
        override fun getDevices(): MutableList<OpenLinkDevice> = hostDevices
        override fun requestSync(deviceId: String?) { calls += "sync:$deviceId" }
        override fun startRecording(request: OpenLinkRecordingRequest?) { calls += "start:${request?.sessionId}" }
        var dies = false
        override fun stopRecording(sessionId: String?) {
            if (dies) throw android.os.DeadObjectException()
            calls += "stop:$sessionId"
        }
        override fun pauseRecording(sessionId: String?, atMillis: Long) { calls += "pause:$sessionId@$atMillis" }
        override fun resumeRecording(sessionId: String?, atMillis: Long) { calls += "resume:$sessionId@$atMillis" }
        override fun lapRecording(sessionId: String?) { calls += "lap:$sessionId" }
        override fun subscribeLive(subscription: OpenLinkLiveSubscription?) { calls += "live:${subscription?.sessionId}" }
        override fun unsubscribeLive(sessionId: String?) { calls += "unlive:$sessionId" }
        var hostSettings = OpenLinkSettings.EMPTY
        var sentSettings: OpenLinkSettings? = null
        override fun setSettings(settings: OpenLinkSettings?) { sentSettings = settings; calls += "setSettings:${settings?.entries?.keys?.sorted()}" }
        override fun getSettings(): OpenLinkSettings = hostSettings
        /** Each set of tiles sent, and which of its tiles came with a file, as the call saw them. */
        val sentTiles = mutableListOf<List<OpenLinkElevationTile>>()
        val sentFiles = mutableListOf<List<OpenLinkElevationTile>>()
        override fun setElevationTiles(tiles: OpenLinkElevationTiles?) {
            if (dies) throw android.os.DeadObjectException()
            sentTiles += tiles!!.withoutDescriptors().tiles
            sentFiles += tiles.tiles.filter { it.descriptor != null }.map { it.withoutDescriptor() }
        }
        var runs = emptyList<OpenLinkRunDynamics>()
        override fun getRunDynamics(sinceMillis: Long): MutableList<OpenLinkRunDynamics> {
            calls += "dynamics:$sinceMillis"
            return OpenLinkRunDynamics.page(runs, sinceMillis).toMutableList()
        }
        var ecgs = emptyList<OpenLinkEcgRecording>()
        override fun getEcgRecordings(sinceMillis: Long): MutableList<OpenLinkEcgRecording> {
            calls += "ecg:$sinceMillis"
            return OpenLinkEcgRecording.page(ecgs, sinceMillis).toMutableList()
        }
        override fun setRecordingProgress(progress: OpenLinkRecordingProgress?) { calls += "progress:${progress?.sessionId}@${progress?.elapsedSeconds}" }
        override fun asBinder(): IBinder? = null
    }

    /** A descriptor that only remembers whether it was closed: the JVM has no real one. */
    private class FakeDescriptor : ParcelFileDescriptor(null as ParcelFileDescriptor?) {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    /** A run of [minutes] minutes that started at [start]. */
    private fun run(start: Long, minutes: Int = 60) = OpenLinkRunDynamics(
        start,
        "w1",
        List(minutes) { OpenLinkRunDynamics.Minute(start + it * 60_000L, 150, 150.0, 3.0, 240.0, 160.0, 5.0, null, null, null, null) },
    )

    private object NoListener : IOpenLinkListener {
        override fun onStateChanged(state: OpenLinkState?) = Unit
        override fun onProfileChanged(profile: OpenLinkProfile?) = Unit
        override fun onDevicesChanged(devices: MutableList<OpenLinkDevice>?) = Unit
        override fun onRecordingStateChanged(state: tech.mmarca.openlink.OpenLinkRecordingState?) = Unit
        override fun onLiveSamples(batch: OpenLinkLiveBatch?) = Unit
        override fun onRecordingMetrics(sessionId: String?, metrics: tech.mmarca.openlink.OpenLinkLiveMetrics?) = Unit
        override fun onDataWritten(written: tech.mmarca.openlink.OpenLinkDataWritten?) = Unit
        override fun onSettingsChanged(settings: OpenLinkSettings?) = Unit
        override fun onElevationTilesChanged(tiles: OpenLinkElevationTiles?) = Unit
        override fun asBinder(): IBinder? = null
    }

    private val trusted = OpenLinkState(trust = OpenLinkTrust.TRUSTED, grantedCapabilities = OpenLink.ALL_CAPABILITIES)
    private val pending = OpenLinkState(trust = OpenLinkTrust.PENDING)
    private var now = 100L
    private val core = OpenLinkClientCore(OpenLink.ALL_CAPABILITIES, "2.17.0", clock = { now })

    private fun lapHost(features: Set<tech.mmarca.openlink.OpenLinkRecordingFeature>, state: OpenLinkState = trusted) =
        FakeHost(state).apply {
            hostDevices[0] = hostDevices[0].copy(recordingFeatures = features)
        }

    private fun record(id: String = "s1") =
        OpenLinkRecordingRequest(id, deviceId = "w1", mode = OpenLinkRecordingMode.RECORD)

    @Test
    fun `a lap is sent only when the device offered LAP`() {
        val host = lapHost(setOf(tech.mmarca.openlink.OpenLinkRecordingFeature.LAP, tech.mmarca.openlink.OpenLinkRecordingFeature.LIVE_METRICS))
        core.onConnected(host, NoListener)
        core.startRecording(record())

        assertThat(core.lapRecording("s1")).isTrue()
        assertThat(host.calls).contains("lap:s1")
        assertThat(core.lapRecording("not-mine")).isFalse()

    }

    @Test
    fun `a device without LAP gets no lap`() {
        val without = lapHost(setOf(tech.mmarca.openlink.OpenLinkRecordingFeature.GPS))
        core.onConnected(without, NoListener)
        core.startRecording(record("s2"))

        assertThat(core.lapRecording("s2")).isFalse()
        assertThat(without.calls.none { it.startsWith("lap") }).isTrue()
    }

    @Test
    fun `a version 6 host gets no lap, even if its device claims the feature`() {
        val v7 = trusted.copy(protocolVersion = 6)
        val host = lapHost(setOf(tech.mmarca.openlink.OpenLinkRecordingFeature.LAP), v7)
        core.onConnected(host, NoListener)
        core.startRecording(record())

        assertThat(core.lapRecording("s1")).isFalse()
        assertThat(host.calls.none { it.startsWith("lap") }).isTrue()
    }

    @Test
    fun `figures arrive for a session the app holds and for no other`() = runTest(UnconfinedTestDispatcher()) {
        val host = lapHost(setOf(tech.mmarca.openlink.OpenLinkRecordingFeature.LIVE_METRICS))
        core.onConnected(host, NoListener)
        core.startRecording(record())
        val heard = mutableListOf<OpenLinkSessionMetrics>()
        val job = launch { core.recordingMetrics.collect { heard += it } }

        core.events.onRecordingMetrics("s1", tech.mmarca.openlink.OpenLinkLiveMetrics(heartRateBpm = 140, zone = 3, atMillis = 7))
        core.events.onRecordingMetrics("someone-elses", tech.mmarca.openlink.OpenLinkLiveMetrics(heartRateBpm = 99))
        core.events.onRecordingMetrics("s1", tech.mmarca.openlink.OpenLinkLiveMetrics(heartRateBpm = 999))

        assertThat(heard.map { it.sessionId }).containsExactly("s1", "s1")
        assertThat(heard[0].metrics.heartRateBpm).isEqualTo(140)
        // An implausible figure is dropped, not clamped.
        assertThat(heard[1].metrics.heartRateBpm).isNull()
        job.cancel()
    }

    @Test
    fun `a stream recording's progress goes to a version 6 host, for a session the app holds, until it is stopped`() {
        val host = FakeHost(trusted)
        core.onConnected(host, NoListener)
        val progress = OpenLinkRecordingProgress("s1", atMillis = 100, phase = OpenLinkRecordingPhase.RECORDING, elapsedSeconds = 12, distanceMetres = 40.0)

        assertThat(core.setRecordingProgress(progress)).isFalse()
        core.startRecording(OpenLinkRecordingRequest("s1"))
        assertThat(core.setRecordingProgress(progress)).isTrue()
        core.stopRecording("s1")
        assertThat(core.setRecordingProgress(progress.copy(elapsedSeconds = 13))).isFalse()

        assertThat(host.calls.filter { it.startsWith("progress") }).containsExactly("progress:s1@12")
    }

    @Test
    fun `a host on version 5 is sent no progress`() {
        val host = FakeHost(trusted.copy(protocolVersion = 5))
        core.onConnected(host, NoListener)
        core.startRecording(OpenLinkRecordingRequest("s1"))

        assertThat(core.setRecordingProgress(OpenLinkRecordingProgress("s1", 100, OpenLinkRecordingPhase.RECORDING, 12))).isFalse()
        assertThat(host.calls.none { it.startsWith("progress") }).isTrue()
    }

    @Test
    fun `run dynamics are read page by page after the time asked, until a page is empty`() {
        // Hour-long runs: 24 fill a page's minutes.
        val host = FakeHost(trusted).apply { runs = (1..50L).map { run(it * 10_000_000) } }
        core.onConnected(host, NoListener)

        val runs = core.runDynamics(sinceMillis = 20_000_000)

        assertThat(runs.map { it.workoutStartMillis }).isEqualTo((3..50L).map { it * 10_000_000 })
        assertThat(host.calls.filter { it.startsWith("dynamics") })
            .containsExactly("dynamics:20000000", "dynamics:260000000", "dynamics:500000000").inOrder()
    }

    @Test
    fun `without the dynamics grant, as with a version 3 host, no run is asked for`() {
        val v3 = trusted.copy(protocolVersion = 3, grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_DYNAMICS)
        val host = FakeHost(v3).apply { runs = listOf(run(5_000)) }
        core.onConnected(host, NoListener)

        assertThat(core.runDynamics(0)).isEmpty()
        assertThat(host.calls.none { it.startsWith("dynamics") }).isTrue()
    }

    @Test
    fun `ECGs are read page by page after the time asked, and not at all without the grant`() {
        val ecgs = (1..10L).map { OpenLinkEcgRecording(it * 1_000, "w1", 500, ShortArray(15_000), 60, null) }
        val host = FakeHost(trusted).apply { this.ecgs = ecgs }
        core.onConnected(host, NoListener)

        assertThat(core.ecgRecordings(sinceMillis = 1_000).map { it.startMillis }).isEqualTo((2..10L).map { it * 1_000 })
        assertThat(host.calls.filter { it.startsWith("ecg") }).containsExactly("ecg:1000", "ecg:5000", "ecg:9000", "ecg:10000").inOrder()

        val v4 = FakeHost(trusted.copy(protocolVersion = 4, grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_ECG))
            .apply { this.ecgs = ecgs }
        core.onConnected(v4, NoListener)
        assertThat(core.ecgRecordings(0)).isEmpty()
        assertThat(v4.calls.none { it.startsWith("ecg") }).isTrue()
    }

    @Test
    fun `the app's later change of a setting wins, also at the same time`() {
        core.onStarting()
        core.setSettings(OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(8_000.0), 50))
        core.setSettings(OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(9_000.0), 50))
        val host = FakeHost(trusted)

        core.onConnected(host, NoListener)

        assertThat(host.sentSettings?.number(OpenLinkSettingKeys.GOAL_STEPS)).isEqualTo(9_000.0)
    }

    @Test
    fun `settings go to a version 3 host once, only the keys OpenLink knows`() {
        core.onStarting()
        core.setSettings(
            OpenLinkSettings(
                mapOf(
                    OpenLinkSettingKeys.GOAL_STEPS.name to OpenLinkSetting(9_000.0, 50),
                    "note.free_text" to OpenLinkSetting(1.0, 50),
                ),
            ),
        )
        val host = FakeHost(trusted)

        core.onConnected(host, NoListener)
        core.onDisconnected()
        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)

        assertThat(host.calls).contains("setSettings:[goal.steps]")
        assertThat(again.calls.none { it.startsWith("setSettings") }).isTrue()
    }

    @Test
    fun `a host that does not grant settings, as a version 2 host does not, is sent none and shows none`() {
        val v2 = trusted.copy(protocolVersion = 2, grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_SETTINGS)
        val host = FakeHost(v2).apply { hostSettings = OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(8_000.0), 50) }
        core.onConnected(host, NoListener)

        core.setSettings(OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_FLOORS, listOf(12.0), 60))
        core.events.onSettingsChanged(host.hostSettings)

        assertThat(host.calls.none { it.startsWith("setSettings") }).isTrue()
        assertThat(core.hostSettings.value.isEmpty).isTrue()
    }

    @Test
    fun `the host's settings replace what the client held, a key it no longer holds included`() {
        core.onConnected(FakeHost(trusted), NoListener)
        val both = OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(9_000.0), 60)
            .with(OpenLinkSettingKeys.GOAL_FLOORS, listOf(12.0), 60)
        val stepsOnly = OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(8_000.0), 50)

        core.events.onSettingsChanged(both)
        core.events.onSettingsChanged(stepsOnly)

        assertThat(core.hostSettings.value).isEqualTo(stepsOnly)
    }

    @Test
    fun `the host's settings are read when the grant is new, not on a change of another capability`() {
        val host = FakeHost(trusted).apply { hostSettings = OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(8_000.0), 50) }
        core.onConnected(host, NoListener)
        host.hostSettings = OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(9_000.0), 60)

        core.events.onStateChanged(trusted.copy(grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_LIVE))

        assertThat(core.hostSettings.value.number(OpenLinkSettingKeys.GOAL_STEPS)).isEqualTo(8_000.0)
    }

    @Test
    fun `the host's settings are gone once the client stops or the host is gone`() {
        val held = OpenLinkSettings().with(OpenLinkSettingKeys.GOAL_STEPS, listOf(8_000.0), 50)
        core.onConnected(FakeHost(trusted).apply { hostSettings = held }, NoListener)
        core.onHostMissing()
        assertThat(core.hostSettings.value.isEmpty).isTrue()

        core.onConnected(FakeHost(trusted).apply { hostSettings = held }, NoListener)
        core.onStopped()
        assertThat(core.hostSettings.value.isEmpty).isTrue()
    }

    @Test
    fun `a dropped setting is counted in the log, without its key or value`() {
        val lines = mutableListOf<String>()
        val logged = OpenLinkClientCore(OpenLink.ALL_CAPABILITIES, "2.17.0", clock = { now }, log = { lines += it })
        logged.setSettings(
            OpenLinkSettings(
                mapOf(
                    OpenLinkSettingKeys.GOAL_STEPS.name to OpenLinkSetting(8_000.0, 50),
                    "profile.name" to OpenLinkSetting(1.0, 50),
                ),
            ),
        )

        assertThat(lines).containsExactly("dropped 1 settings")
    }

    @Test
    fun `the host's settings come in checked, and not without the capability`() {
        val host = FakeHost(trusted).apply {
            hostSettings = OpenLinkSettings(
                mapOf(
                    OpenLinkSettingKeys.GOAL_STEPS.name to OpenLinkSetting(8_000.0, 50),
                    // Out of range: no floors goal of a million.
                    OpenLinkSettingKeys.GOAL_FLOORS.name to OpenLinkSetting(1_000_000.0, 50),
                ),
            )
        }
        core.onConnected(host, NoListener)
        assertThat(core.hostSettings.value.number(OpenLinkSettingKeys.GOAL_STEPS)).isEqualTo(8_000.0)
        assertThat(core.hostSettings.value.number(OpenLinkSettingKeys.GOAL_FLOORS)).isNull()

        core.events.onStateChanged(trusted.copy(grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_SETTINGS))
        core.events.onSettingsChanged(host.hostSettings)

        assertThat(core.hostSettings.value.isEmpty).isTrue()
    }

    @Test
    fun `a trusted connection catches up on devices and the host's profile`() {
        core.onConnected(FakeHost(trusted), NoListener)

        assertThat(core.status.value).isEqualTo(OpenLinkStatus.Connected(trusted))
        assertThat(core.devices.value.single().id).isEqualTo("w1")
        assertThat(core.hostProfile.value?.birthYear).isEqualTo(1990)
    }

    @Test
    fun `while pending nothing is sent, and a grant flushes what the app asked for`() {
        val host = FakeHost(pending)
        core.onConnected(host, NoListener)

        core.setProfile(OpenLinkProfile(birthYear = 1985))
        core.startRecording(OpenLinkRecordingRequest("r1"))
        core.subscribeLive(OpenLinkLiveSubscription("r1"))
        assertThat(host.calls).containsExactly("hello:${OpenLink.ALL_CAPABILITIES.sorted()}", "listener")
        assertThat(core.devices.value).isEmpty()

        core.events.onStateChanged(trusted)

        assertThat(host.calls).containsAtLeast("setProfile:1985", "start:r1", "live:r1")
    }

    @Test
    fun `a reconnect replays the sessions the app still holds, not the stopped ones`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(OpenLinkRecordingRequest("r1"))
        core.startRecording(OpenLinkRecordingRequest("r2"))
        core.stopRecording("r1")
        core.onDisconnected()
        assertThat(core.status.value).isEqualTo(OpenLinkStatus.Connecting)

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)

        assertThat(again.calls).contains("start:r2")
        assertThat(again.calls).doesNotContain("start:r1")
    }

    @Test
    fun `a profile pushed while disconnected goes out on the next connection, once`() {
        core.onStarting()
        core.setProfile(OpenLinkProfile(birthYear = 1985))
        val host = FakeHost(trusted)

        core.onConnected(host, NoListener)
        core.onDisconnected()
        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)

        assertThat(host.calls.count { it.startsWith("setProfile") }).isEqualTo(1)
        assertThat(again.calls.none { it.startsWith("setProfile") }).isTrue()
    }

    @Test
    fun `live samples reach the app only for a session it holds`() = runTest(UnconfinedTestDispatcher()) {
        core.onConnected(FakeHost(trusted), NoListener)
        val received = mutableListOf<OpenLinkLiveBatch>()
        backgroundScope.launch { core.liveBatches.collect(received::add) }
        core.subscribeLive(OpenLinkLiveSubscription("r1"))
        val batch = OpenLinkLiveBatch("r1", "w1", listOf(OpenLinkSample(OpenLinkSampleType.HEART_RATE, 1, 120.0)))

        core.events.onLiveSamples(batch.copy(sessionId = "other"))
        core.events.onLiveSamples(batch)
        core.unsubscribeLive("r1")
        core.events.onLiveSamples(batch)

        assertThat(received).containsExactly(batch)
    }

    @Test
    fun `losing trust clears the devices`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.events.onStateChanged(OpenLinkState(trust = OpenLinkTrust.BLOCKED))

        assertThat(core.devices.value).isEmpty()
        assertThat(core.hostProfile.value).isNull()
    }

    @Test
    fun `stopping clears the listener first, so the host sees the app go`() {
        val host = FakeHost(trusted)
        core.onConnected(host, NoListener)

        core.onStopped()

        assertThat(host.calls.last()).isEqualTo("clear")
        assertThat(core.status.value).isEqualTo(OpenLinkStatus.Stopped)
    }

    @Test
    fun `a host that is installed but refuses the binding is unreachable, not missing`() {
        core.onHostMissing(installed = true)
        assertThat(core.status.value).isEqualTo(OpenLinkStatus.Unreachable)

        core.onStarting()
        assertThat(core.status.value).isEqualTo(OpenLinkStatus.Connecting)

        core.onHostMissing(installed = false)
        assertThat(core.status.value).isEqualTo(OpenLinkStatus.HostMissing)
    }

    @Test
    fun `the profile exchange time moves when a profile goes out or comes in`() {
        val host = FakeHost(pending).apply { hostProfile = OpenLinkProfile.EMPTY }
        core.onConnected(host, NoListener)
        core.setProfile(OpenLinkProfile(birthYear = 1985))
        assertThat(core.profileExchangedAtMillis.value).isEqualTo(0L)

        now = 200L
        core.events.onStateChanged(trusted)
        assertThat(core.profileExchangedAtMillis.value).isEqualTo(200L)

        now = 300L
        core.events.onProfileChanged(OpenLinkProfile(birthYear = 1990, updatedAtMillis = 9))
        assertThat(core.profileExchangedAtMillis.value).isEqualTo(300L)
    }

    @Test
    fun `a host is bound only under a known key or the key the user approved`() {
        val known = setOf("AA:BB")
        val official = OpenLinkSigners("aabb")
        val other = OpenLinkSigners("1234")

        assertThat(hostTrusted(official, known, approved = null)).isTrue()
        assertThat(hostTrusted(other, known, approved = null)).isFalse()
        assertThat(hostTrusted(other, known, approved = "1234")).isTrue()
        // The approval was for that key: the same package under another one asks again.
        assertThat(hostTrusted(OpenLinkSigners("9999"), known, approved = "1234")).isFalse()
        // A key rotated from a known or an approved one carries its trust.
        assertThat(hostTrusted(OpenLinkSigners("eeff", past = setOf("aabb")), known, approved = null)).isTrue()
        assertThat(hostTrusted(OpenLinkSigners("eeff", past = setOf("1234")), emptySet(), approved = "1234")).isTrue()
    }

    @Test
    fun `an untrusted host is reported with its key and holds nothing`() {
        val core = OpenLinkClientCore(setOf("devices"), "1.0")
        core.onStarting()

        core.onHostUntrusted("1234")

        assertThat(core.status.value).isEqualTo(OpenLinkStatus.HostUntrusted("1234"))
        assertThat(core.devices.value).isEmpty()
        core.onStarting()
        assertThat(core.status.value).isEqualTo(OpenLinkStatus.Connecting)
    }

    @Test
    fun `the state the host repeats when the listener registers is not caught up on twice`() {
        val host = FakeHost(trusted)
        core.onConnected(host, NoListener)
        host.hostDevices.clear()

        core.events.onStateChanged(trusted)
        assertThat(core.devices.value).hasSize(1)

        // A real change is applied.
        core.events.onStateChanged(trusted.copy(grantedCapabilities = setOf(OpenLink.CAPABILITY_PROFILE)))
        assertThat(core.devices.value).isEmpty()
    }

    @Test
    fun `a host that lost its approval is told, and what it still sends is dropped`() = runTest(UnconfinedTestDispatcher()) {
        val host = FakeHost(trusted)
        core.onConnected(host, NoListener)
        core.subscribeLive(OpenLinkLiveSubscription("r1", types = setOf(OpenLinkSampleType.HEART_RATE)))
        val received = mutableListOf<OpenLinkLiveBatch>()
        val job = launch { core.liveBatches.collect { received += it } }

        core.onHostUntrusted("1234")
        core.events.onLiveSamples(OpenLinkLiveBatch("r1", "w1", listOf(OpenLinkSample(OpenLinkSampleType.HEART_RATE, 1L, 60.0))))
        core.events.onStateChanged(trusted)

        assertThat(host.calls).contains("clear")
        assertThat(received).isEmpty()
        assertThat(core.status.value).isEqualTo(OpenLinkStatus.HostUntrusted("1234"))
        job.cancel()
    }

    @Test
    fun `a pause is sent, replayed after a reconnect and cleared by a resume`() {
        val first = FakeHost(trusted)
        core.onConnected(first, NoListener)
        core.startRecording(OpenLinkRecordingRequest("r1", deviceId = "w1", mode = OpenLinkRecordingMode.RECORD))
        core.pauseRecording("r1", atMillis = 200)
        core.pauseRecording("nope", atMillis = 201)
        assertThat(first.calls).containsAtLeast("start:r1", "pause:r1@200")
        assertThat(first.calls.filter { it.endsWith("@201") }).isEmpty()

        core.onDisconnected()
        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls.filter { it == "start:r1" || it.startsWith("pause:") }).containsExactly("start:r1", "pause:r1@200").inOrder()

        core.resumeRecording("r1", atMillis = 300)
        core.onDisconnected()
        val third = FakeHost(trusted)
        core.onConnected(third, NoListener)
        assertThat(third.calls.filter { it.startsWith("pause:") }).isEmpty()
    }

    @Test
    fun `a record session is not sent to a host that speaks version 1`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        val host = FakeHost(trusted.copy(protocolVersion = 1))
        core.onConnected(host, NoListener)

        core.startRecording(OpenLinkRecordingRequest("r1", deviceId = "w1", mode = OpenLinkRecordingMode.RECORD))

        assertThat(host.calls).doesNotContain("start:r1")
        assertThat(core.activeRecordings()).isEmpty()
        assertThat(seen.single().phase).isEqualTo(OpenLinkRecordingPhase.FAILED)
        assertThat(seen.single().reason).isEqualTo(OpenLinkRecordingState.REASON_UNSUPPORTED)
        job.cancel()
    }

    @Test
    fun `a stream session still works against a host that speaks version 1`() {
        val host = FakeHost(trusted.copy(protocolVersion = 1))
        core.onConnected(host, NoListener)

        core.startRecording(OpenLinkRecordingRequest("r1"))

        assertThat(host.calls).contains("start:r1")
    }

    @Test
    fun `a pause reads as a recording to a version 1 peer`() {
        val paused = OpenLinkRecordingState("r1", "w1", OpenLinkRecordingPhase.PAUSED)

        assertThat(paused.forVersion(1).phase).isEqualTo(OpenLinkRecordingPhase.RECORDING)
        assertThat(paused.forVersion(2).phase).isEqualTo(OpenLinkRecordingPhase.PAUSED)
    }

    @Test
    fun `a record session the host ends is not replayed, a stream session is`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(OpenLinkRecordingRequest("rec", deviceId = "w1", mode = OpenLinkRecordingMode.RECORD))
        core.pauseRecording("rec", atMillis = 200)
        core.startRecording(OpenLinkRecordingRequest("str"))

        core.events.onRecordingStateChanged(OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_ON_DEVICE))
        core.events.onRecordingStateChanged(OpenLinkRecordingState("str", "w1", OpenLinkRecordingPhase.FAILED, OpenLinkRecordingState.REASON_NOT_CONNECTED))

        assertThat(core.activeRecordings()).containsExactly("str")
        core.onDisconnected()
        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls).contains("start:str")
        assertThat(again.calls.filter { it.endsWith(":rec") || it.contains(":rec@") }).isEmpty()
    }

    private val record = OpenLinkRecordingRequest("rec", deviceId = "w1", mode = OpenLinkRecordingMode.RECORD)

    @Test
    fun `a stop of a recorded workout while disconnected is sent on the reconnect`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.onDisconnected()

        core.stopRecording("rec")

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls).contains("stop:rec")
        assertThat(again.calls).doesNotContain("start:rec")
        // Sent again on each connection until the end comes.
        core.onDisconnected()
        val third = FakeHost(trusted)
        core.onConnected(third, NoListener)
        assertThat(third.calls).contains("stop:rec")
        core.events.onRecordingStateChanged(OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_BY_CLIENT, now))
        core.onDisconnected()
        val fourth = FakeHost(trusted)
        core.onConnected(fourth, NoListener)
        assertThat(fourth.calls).doesNotContain("stop:rec")
    }

    @Test
    fun `the end of a stopped workout reported while unbound is asked for again on the reconnect`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        // The stop is delivered; the end comes while the client is away.
        core.stopRecording("rec")
        core.onDisconnected()

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls).contains("stop:rec")
        assertThat(core.activeRecordings()).doesNotContain("rec")
        // The host answers the repeated stop with the remembered end.
        val end = OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_ON_DEVICE, now)
        core.events.onRecordingStateChanged(end)
        assertThat(seen).containsExactly(end)
        job.cancel()
    }

    @Test
    fun `a recorded workout under the id of the app's stream session fails and keeps the stream session`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        val host = FakeHost(trusted)
        core.onConnected(host, NoListener)
        core.startRecording(OpenLinkRecordingRequest("rec"))

        core.startRecording(record)
        assertThat(seen.single().phase).isEqualTo(OpenLinkRecordingPhase.FAILED)
        assertThat(seen.single().reason).isEqualTo(OpenLinkRecordingState.REASON_BUSY)
        assertThat(host.calls.count { it == "start:rec" }).isEqualTo(1)

        core.stopRecording("rec")
        assertThat(host.calls).contains("stop:rec")
        job.cancel()
    }

    @Test
    fun `a stop of a recorded workout no host was sent ends it here, and sends nothing`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        val host = FakeHost(pending)
        core.onConnected(host, NoListener)
        core.startRecording(record)

        core.stopRecording("rec")
        core.events.onStateChanged(trusted)

        assertThat(seen).containsExactly(
            OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_BY_CLIENT, now),
        )
        assertThat(host.calls.filter { it.endsWith(":rec") }).isEmpty()
        job.cancel()
    }

    @Test
    fun `a stop of a stream session while disconnected is not owed, the unbind ended it`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(OpenLinkRecordingRequest("str"))
        core.onDisconnected()
        core.stopRecording("str")

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls.filter { it.endsWith(":str") }).isEmpty()
    }

    @Test
    fun `a resume while disconnected is sent on the reconnect, with its time`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.pauseRecording("rec", atMillis = 200)
        core.onDisconnected()

        core.resumeRecording("rec", atMillis = 300)

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls.filter { it == "start:rec" || it.startsWith("pause:") || it.startsWith("resume:") })
            .containsExactly("start:rec", "resume:rec@300").inOrder()
    }

    @Test
    fun `losing the recording capability drops the stops owed`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.onDisconnected()
        core.stopRecording("rec")

        val noRecording = trusted.copy(grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_RECORDING)
        core.onConnected(FakeHost(noRecording), NoListener)
        core.onDisconnected()
        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls).doesNotContain("stop:rec")
    }

    @Test
    fun `a fuller end of an ended workout still reaches the app, other sessions do not`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        val first = OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_BY_CLIENT, 10)
        val fuller = first.copy(summary = tech.mmarca.openlink.OpenLinkWorkoutSummary(heartRateRecovery1MinBpm = 31), atMillis = 130)

        core.events.onRecordingStateChanged(first)
        core.events.onRecordingStateChanged(fuller)
        core.events.onRecordingStateChanged(OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.RECORDING))
        core.events.onRecordingStateChanged(OpenLinkRecordingState("other", "w1", OpenLinkRecordingPhase.STOPPED))

        assertThat(seen).containsExactly(first, fuller).inOrder()
        job.cancel()
    }

    @Test
    fun `data written reaches the app only under devices`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<tech.mmarca.openlink.OpenLinkDataWritten>()
        val job = launch { core.dataWritten.collect { seen += it } }
        val written = tech.mmarca.openlink.OpenLinkDataWritten(setOf("HeartRate"), 1, 2)
        core.onConnected(FakeHost(trusted.copy(grantedCapabilities = setOf(OpenLink.CAPABILITY_PROFILE))), NoListener)
        core.events.onDataWritten(written)
        assertThat(seen).isEmpty()

        core.events.onStateChanged(trusted)
        core.events.onDataWritten(written)
        assertThat(seen).containsExactly(written)
        job.cancel()
    }

    @Test
    fun `the end of a workout the app stopped still reaches it, with its summary`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)

        core.stopRecording("rec")
        val end = OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_BY_CLIENT, 10,
            tech.mmarca.openlink.OpenLinkWorkoutSummary(trimp = 12.0))
        core.events.onRecordingStateChanged(end)

        assertThat(seen).containsExactly(end)
        job.cancel()
    }

    @Test
    fun `a newer state from the host replaces the app's wish, so an old pause is not sent again`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.pauseRecording("rec", atMillis = 1)
        // Resumed on the watch at 2.
        core.events.onRecordingStateChanged(OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.RECORDING, atMillis = 2))
        core.onDisconnected()

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls.filter { it.startsWith("pause:") || it.startsWith("resume:") }).isEmpty()
    }

    @Test
    fun `a wish newer than the host's last state is still sent again`() {
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.events.onRecordingStateChanged(OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.RECORDING, atMillis = 2))
        core.onDisconnected()
        core.pauseRecording("rec", atMillis = 3)

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls).contains("pause:rec@3")
    }

    @Test
    fun `a stream session has no pause`() {
        val host = FakeHost(trusted)
        core.onConnected(host, NoListener)
        core.startRecording(OpenLinkRecordingRequest("str"))

        core.pauseRecording("str", atMillis = 1)
        core.resumeRecording("str", atMillis = 2)

        assertThat(host.calls.filter { it.startsWith("pause:") || it.startsWith("resume:") }).isEmpty()
    }

    @Test
    fun `a stop the dying host did not take is sent to the next one`() {
        val dying = FakeHost(trusted)
        core.onConnected(dying, NoListener)
        core.startRecording(record)
        dying.dies = true

        runCatching { core.stopRecording("rec") }
        core.onDisconnected()

        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        assertThat(again.calls).contains("stop:rec")
    }

    @Test
    fun `a recorded workout ends with the capability, and a later grant does not begin it again`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.onDisconnected()

        // Revoked while the app was away: it hears it in the next hello.
        val noRecording = trusted.copy(grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_RECORDING)
        core.onConnected(FakeHost(noRecording), NoListener)

        assertThat(core.activeRecordings()).isEmpty()
        assertThat(seen.single().phase).isEqualTo(OpenLinkRecordingPhase.STOPPED)
        assertThat(seen.single().reason).isEqualTo(OpenLinkRecordingState.REASON_HOST_STOPPED)
        val regranted = FakeHost(trusted)
        core.onDisconnected()
        core.onConnected(regranted, NoListener)
        assertThat(regranted.calls).doesNotContain("start:rec")
        job.cancel()
    }

    @Test
    fun `a recorded workout asked for while pending is sent once it is granted`() {
        val host = FakeHost(pending)
        core.onConnected(host, NoListener)
        core.startRecording(record)

        core.events.onStateChanged(trusted)

        assertThat(host.calls).contains("start:rec")
    }

    @Test
    fun `a workout the host refused can be tried again with the same id`() {
        val host = FakeHost(trusted)
        core.onConnected(host, NoListener)
        core.startRecording(record)
        core.events.onRecordingStateChanged(OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.FAILED, OpenLinkRecordingState.REASON_BUSY))

        core.startRecording(record)

        assertThat(host.calls.filter { it == "start:rec" }).hasSize(2)
    }

    @Test
    fun `a stopped workout whose end the app missed ends with the capability, once`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.stopRecording("rec")
        core.onDisconnected()

        val noRecording = trusted.copy(grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_RECORDING)
        core.onConnected(FakeHost(noRecording), NoListener)
        core.onDisconnected()
        core.onConnected(FakeHost(noRecording), NoListener)

        assertThat(seen.map { it.sessionId to it.reason }).containsExactly("rec" to OpenLinkRecordingState.REASON_HOST_STOPPED)
        job.cancel()
    }

    @Test
    fun `a stopped workout whose end arrived is not ended again by a lost capability`() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<OpenLinkRecordingState>()
        val job = launch { core.recordingStates.collect { seen += it } }
        core.onConnected(FakeHost(trusted), NoListener)
        core.startRecording(record)
        core.stopRecording("rec")
        val end = OpenLinkRecordingState("rec", "w1", OpenLinkRecordingPhase.STOPPED, OpenLinkRecordingState.REASON_STOPPED_BY_CLIENT, 10)
        core.events.onRecordingStateChanged(end)

        core.events.onStateChanged(trusted.copy(grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_RECORDING))

        assertThat(seen).containsExactly(end)
        job.cancel()
    }

    // --- elevation tiles (version 4)

    private fun tile(longitude: Int, at: Long = 1_800_000_000_000L) =
        OpenLinkElevationTile(45, longitude, OpenLinkElevationTile.SIZE_THREE_ARC_SECONDS, at)

    private val opened = mutableListOf<FakeDescriptor>()
    private val open: (OpenLinkElevationTile) -> ParcelFileDescriptor? = { FakeDescriptor().also { opened += it } }

    @Test
    fun `the tiles are named first, and the files the host lacks follow its answer`() {
        val host = FakeHost(trusted)
        core.setElevationTiles(listOf(tile(7), tile(8)), open)

        core.onConnected(host, NoListener)

        assertThat(host.sentTiles).containsExactly(listOf(tile(7), tile(8)))
        assertThat(host.sentFiles).containsExactly(emptyList<OpenLinkElevationTile>())

        core.events.onElevationTilesChanged(OpenLinkElevationTiles(listOf(tile(7))))

        assertThat(host.sentTiles.last()).containsExactly(tile(7), tile(8))
        assertThat(host.sentFiles.last()).containsExactly(tile(8))
        assertThat(opened.single().closed).isTrue()
        assertThat(core.hostElevationTiles.value).containsExactly(tile(7))
    }

    @Test
    fun `nothing more is sent once the host holds every tile`() {
        val host = FakeHost(trusted)
        core.setElevationTiles(listOf(tile(7)), open)
        core.onConnected(host, NoListener)

        core.events.onElevationTilesChanged(OpenLinkElevationTiles(listOf(tile(7, at = 1_800_000_000_400L))))

        assertThat(host.sentTiles).hasSize(1)
        assertThat(opened).isEmpty()
    }

    @Test
    fun `the files go a few at a time, each answer bringing the next`() {
        val host = FakeHost(trusted)
        val shared = (0 until OpenLinkElevationTiles.MAX_DESCRIPTORS + 1).map(::tile)
        core.setElevationTiles(shared, open)
        core.onConnected(host, NoListener)

        core.events.onElevationTilesChanged(OpenLinkElevationTiles.EMPTY)
        core.events.onElevationTilesChanged(OpenLinkElevationTiles(shared.take(OpenLinkElevationTiles.MAX_DESCRIPTORS)))
        core.events.onElevationTilesChanged(OpenLinkElevationTiles(shared))

        assertThat(host.sentFiles).containsExactly(
            emptyList<OpenLinkElevationTile>(),
            shared.take(OpenLinkElevationTiles.MAX_DESCRIPTORS),
            shared.takeLast(1),
        ).inOrder()
        assertThat(opened.all { it.closed }).isTrue()
    }

    @Test
    fun `a tile the host did not keep is not offered again on the same connection, but is on the next`() {
        val host = FakeHost(trusted)
        core.setElevationTiles(listOf(tile(7)), open)
        core.onConnected(host, NoListener)
        core.events.onElevationTilesChanged(OpenLinkElevationTiles.EMPTY)

        core.events.onElevationTilesChanged(OpenLinkElevationTiles.EMPTY)

        assertThat(host.sentFiles).containsExactly(emptyList<OpenLinkElevationTile>(), listOf(tile(7))).inOrder()

        core.onDisconnected()
        val again = FakeHost(trusted)
        core.onConnected(again, NoListener)
        core.events.onElevationTilesChanged(OpenLinkElevationTiles.EMPTY)

        assertThat(again.sentFiles).containsExactly(emptyList<OpenLinkElevationTile>(), listOf(tile(7))).inOrder()
    }

    @Test
    fun `a tile that does not open is named without a file, and counted`() {
        val log = mutableListOf<String>()
        val logged = OpenLinkClientCore(OpenLink.ALL_CAPABILITIES, "2.19.0", clock = { now }, log = { log += it })
        val host = FakeHost(trusted)
        logged.setElevationTiles(listOf(tile(7))) { null }
        logged.onConnected(host, NoListener)

        logged.events.onElevationTilesChanged(OpenLinkElevationTiles.EMPTY)

        assertThat(host.sentFiles.last()).isEmpty()
        assertThat(log).containsExactly("1 elevation tiles did not open")
    }

    @Test
    fun `a change of the set is said at once, and none is said as an empty set`() {
        val host = FakeHost(trusted)
        core.setElevationTiles(listOf(tile(7)), open)
        core.onConnected(host, NoListener)
        core.events.onElevationTilesChanged(OpenLinkElevationTiles(listOf(tile(7))))

        core.setElevationTiles(listOf(tile(7), tile(8)), open)
        core.setElevationTiles(emptyList(), open)

        assertThat(host.sentTiles.takeLast(2)).containsExactly(listOf(tile(7), tile(8)), emptyList<OpenLinkElevationTile>()).inOrder()
        assertThat(host.sentFiles.takeLast(2)).containsExactly(listOf(tile(8)), emptyList<OpenLinkElevationTile>()).inOrder()
    }

    @Test
    fun `an app that never shared tiles tells the host nothing`() {
        val host = FakeHost(trusted)

        core.onConnected(host, NoListener)
        core.events.onElevationTilesChanged(OpenLinkElevationTiles(listOf(tile(7))))

        assertThat(host.sentTiles).isEmpty()
        assertThat(core.hostElevationTiles.value).containsExactly(tile(7))
    }

    @Test
    fun `without the capability no tile is named and the host's are not known`() {
        val v3 = trusted.copy(protocolVersion = 3, grantedCapabilities = OpenLink.ALL_CAPABILITIES - OpenLink.CAPABILITY_ELEVATION)
        val host = FakeHost(v3)
        core.setElevationTiles(listOf(tile(7)), open)

        core.onConnected(host, NoListener)
        core.events.onElevationTilesChanged(OpenLinkElevationTiles(listOf(tile(7))))

        assertThat(host.sentTiles).isEmpty()
        assertThat(core.hostElevationTiles.value).isNull()

        core.events.onStateChanged(trusted)

        assertThat(host.sentTiles).containsExactly(listOf(tile(7)))
    }

    @Test
    fun `the files opened for a host that died are closed`() {
        val host = FakeHost(trusted)
        core.setElevationTiles(listOf(tile(7)), open)
        core.onConnected(host, NoListener)
        host.dies = true

        runCatching { core.events.onElevationTilesChanged(OpenLinkElevationTiles.EMPTY) }

        assertThat(opened.single().closed).isTrue()
    }
}
