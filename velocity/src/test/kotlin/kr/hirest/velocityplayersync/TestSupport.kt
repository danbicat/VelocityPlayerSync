package kr.hirest.velocityplayersync

import kr.hirest.velocityplayersync.config.DuplicateLoginAction
import kr.hirest.velocityplayersync.config.DuplicateLoginSettings
import kr.hirest.velocityplayersync.config.MaxPlayersMode
import kr.hirest.velocityplayersync.config.PingSettings
import kr.hirest.velocityplayersync.config.PluginConfig
import kr.hirest.velocityplayersync.config.RedisFailureMode
import kr.hirest.velocityplayersync.config.RedisSettings
import kr.hirest.velocityplayersync.config.SyncSettings
import kr.hirest.velocityplayersync.config.TabGhostCleanupSettings
import kr.hirest.velocityplayersync.model.GlobalPlayer
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.fail

fun testConfig(
    proxyId: String,
    redisPort: Int,
    duplicateLogin: DuplicateLoginSettings = DuplicateLoginSettings(true, DuplicateLoginAction.KICK_OLD),
    heartbeatMs: Long = 300,
    redisTimeoutMs: Int = 2000,
) = PluginConfig(
    proxyId = proxyId,
    redis = RedisSettings("redis://127.0.0.1:$redisPort/0", "vpstest", redisTimeoutMs),
    // 테스트가 빨리 끝나도록 실제 기본값(5s/15s/10s)보다 훨씬 짧게 잡는다.
    sync = SyncSettings(
        heartbeatInterval = Duration.ofMillis(heartbeatMs),
        proxyTimeout = Duration.ofMillis(maxOf(1500, heartbeatMs * 2)),
        fullResyncInterval = Duration.ofMillis(500),
    ),
    ping = PingSettings(true, MaxPlayersMode.KEEP, 500, 1, true, 12, RedisFailureMode.LOCAL_ONLY),
    duplicateLogin = duplicateLogin,
    tabGhostCleanup = TabGhostCleanupSettings(true, TAB_CHANNEL),
    messages = emptyMap(),
)

const val TAB_CHANNEL = "TAB_4_test"

fun player(name: String, proxyId: String, server: String? = null, vanished: Boolean = false, joinedAt: Long = 1000L) =
    GlobalPlayer(uuidOf(name), name, proxyId, server, joinedAt, vanished)

/** 이름마다 항상 같은 UUID */
fun uuidOf(name: String): UUID = UUID.nameUUIDFromBytes("test:$name".toByteArray())

/**
 * Redis 앞에 두는 TCP 중계. [freeze] 하면 그때까지의 연결은 끊김 신호 없이 조용히 멈추고, 새 연결은 정상으로 동작한다
 * (Redis 호스트 강제 재부팅이나 경로 단절 뒤의 상태). [cut] 이 true 인 동안은 새 연결도 되지 않는다.
 */
class TcpRelay(private val targetPort: Int) : AutoCloseable {
    private val server = ServerSocket(0)
    private val sockets = CopyOnWriteArrayList<Socket>()
    @Volatile private var generation = 0
    @Volatile var cut = false
        set(value) {
            field = value
            if (value) freeze()
        }
    val port: Int get() = server.localPort

    init {
        background {
            while (true) {
                val client = server.accept()
                if (cut) {
                    client.close()
                    continue
                }
                val target = Socket("127.0.0.1", targetPort)
                sockets += listOf(client, target)
                val mine = generation
                background { pump(client, target, mine) }
                background { pump(target, client, mine) }
            }
        }
    }

    fun freeze() {
        generation++
    }

    private fun pump(from: Socket, to: Socket, mine: Int) {
        val buffer = ByteArray(8192)
        while (true) {
            val read = from.getInputStream().read(buffer)
            val frozen = mine != generation
            if (read < 0) return if (frozen) Unit else to.close() // 멈춘 연결은 끊긴 것도 알리지 않는다
            if (frozen) continue
            to.getOutputStream().write(buffer, 0, read)
        }
    }

    private fun background(block: () -> Unit) {
        Thread { runCatching(block) }.apply { isDaemon = true }.start()
    }

    override fun close() {
        server.close()
        sockets.forEach { it.close() }
    }
}

fun freePort(): Int = ServerSocket(0).use { it.localPort }

/** [condition] 이 참이 될 때까지 기다린다. */
fun eventually(timeoutMs: Long = 5000, message: () -> String = { "조건을 만족하지 못했습니다" }, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(50)
    }
    if (!condition()) fail("${timeoutMs}ms 안에 " + message())
}
