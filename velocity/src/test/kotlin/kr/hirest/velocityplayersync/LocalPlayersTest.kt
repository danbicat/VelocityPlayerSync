package kr.hirest.velocityplayersync

import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PostLoginEvent
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import kr.hirest.velocityplayersync.listener.ConnectionListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.Optional
import java.util.UUID
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 이 프록시의 접속자 목록이 실제 접속 상태와 어긋나지 않는지 확인한다.
 * Velocity 는 인터페이스만 흉내 내고, Redis 는 없는 주소를 쓴다(이 목록은 Redis 없이도 맞아야 한다).
 */
class LocalPlayersTest {

    @TempDir
    lateinit var dataDirectory: Path

    /** `server.allPlayers` 를 부를 때마다 실행한다. 리로드 도중의 변화를 흉내 낼 때 바꾼다. */
    private var allPlayers: () -> List<Player> = { emptyList() }
    private var connected: List<Player> = emptyList()

    private lateinit var plugin: VelocityPlayerSync
    private lateinit var listener: ConnectionListener

    @BeforeEach
    fun startPlugin() {
        dataDirectory.resolve("config.yml").writeText(
            """
            proxy-id: "a"
            redis:
              url: "redis://127.0.0.1:${freePort()}/0"
            """.trimIndent(),
        )
        allPlayers = { connected }
        val server = stub(
            ProxyServer::class.java,
            "getAllPlayers" to { allPlayers() },
            "getPlayer" to { args -> Optional.ofNullable(connected.firstOrNull { it.uniqueId == args[0] }) },
        )
        plugin = VelocityPlayerSync(server, LoggerFactory.getLogger("proxy-a"), dataDirectory)
        plugin.onProxyInitialization(ProxyInitializeEvent())
        listener = ConnectionListener(plugin)
    }

    @AfterEach
    fun stopPlugin() {
        plugin.onProxyShutdown(ProxyShutdownEvent())
    }

    private fun velocityPlayer(name: String, active: Boolean = true): Player = stub(
        Player::class.java,
        "getUniqueId" to { uuidOf(name) },
        "getUsername" to { name },
        "isActive" to { active },
    )

    private fun listed(): Set<UUID> = assertNotNull(plugin.runtime).registry.localPlayers().map { it.uuid }.toSet()

    @Test
    fun `a disconnect handled before the login does not leave a ghost`() {
        // Velocity 는 두 이벤트를 스레드 풀에서 따로 실행하므로 순서가 바뀔 수 있다.
        val steve = velocityPlayer("Steve", active = false)
        listener.onDisconnect(DisconnectEvent(steve, DisconnectEvent.LoginStatus.PRE_SERVER_JOIN))
        listener.onPostLogin(PostLoginEvent(steve))
        assertEquals(emptySet(), listed())
    }

    @Test
    fun `a late login event of a closed session keeps the new session of the same account`() {
        val current = velocityPlayer("Steve")
        connected = listOf(current)
        listener.onPostLogin(PostLoginEvent(current))

        listener.onPostLogin(PostLoginEvent(velocityPlayer("Steve", active = false)))
        assertEquals(setOf(uuidOf("Steve")), listed())
    }

    @Test
    fun `players who leave or join while reloading are not missed`() {
        val stays = velocityPlayer("stays")
        val leaves = velocityPlayer("leaves")
        val joins = velocityPlayer("joins")
        connected = listOf(stays, leaves)
        connected.forEach { listener.onPostLogin(PostLoginEvent(it)) }

        allPlayers = {
            // 새 목록을 만든 직후, 이벤트가 아직 이전 runtime 으로 가는 동안 나가고 들어온다.
            val before = connected
            if (leaves in connected) {
                connected = listOf(stays, joins)
                listener.onDisconnect(DisconnectEvent(leaves, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
                listener.onPostLogin(PostLoginEvent(joins))
            }
            before
        }
        plugin.reload()
        assertEquals(setOf(uuidOf("stays"), uuidOf("joins")), listed())
    }

    @Test
    fun `vanish and server changes while reloading are not missed`() {
        val staff = velocityPlayer("staff")
        connected = listOf(staff)
        listener.onPostLogin(PostLoginEvent(staff))

        var changed = false
        allPlayers = {
            if (!changed) {
                changed = true
                plugin.runtime?.sync?.setVanished(uuidOf("staff"), true)
                plugin.runtime?.sync?.onServerSwitch(uuidOf("staff"), "survival")
            }
            connected
        }
        plugin.reload()
        val entry = assertNotNull(plugin.runtime?.registry?.local(uuidOf("staff")))
        assertEquals(true, entry.vanished)
        assertEquals("survival", entry.server)
    }

    @Test
    fun `reload keeps everything as it was when nothing changed`() {
        val steve = velocityPlayer("Steve")
        connected = listOf(steve)
        listener.onPostLogin(PostLoginEvent(steve))
        val before = assertNotNull(plugin.runtime?.registry?.local(uuidOf("Steve")))
        plugin.reload()
        assertEquals(before, plugin.runtime?.registry?.local(uuidOf("Steve")))
        assertNull(plugin.runtime?.registry?.local(uuidOf("Alex")))
    }

    /** [answers] 에 없는 메서드는 빈 값(false, 0, 빈 목록, 또 다른 stub)을 돌려주는 [type] 구현 */
    private fun <T> stub(type: Class<T>, vararg answers: Pair<String, (Array<out Any?>) -> Any?>): T {
        val byName = answers.toMap()
        val instance = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            val result = method.returnType
            when {
                method.name in byName -> byName.getValue(method.name)(args ?: emptyArray())
                method.name == "equals" -> self === args[0]
                method.name == "hashCode" -> System.identityHashCode(self)
                method.name == "toString" -> "stub ${type.simpleName}"
                result == Boolean::class.javaPrimitiveType -> false
                result == Int::class.javaPrimitiveType -> 0
                result == Long::class.javaPrimitiveType -> 0L
                result == Optional::class.java -> Optional.empty<Any>()
                Collection::class.java.isAssignableFrom(result) -> emptyList<Any>()
                result.isInterface -> stub(result)
                else -> null
            }
        }
        return type.cast(instance)
    }
}
