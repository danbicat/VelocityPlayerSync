package kr.hirest.velocityplayersync.sync

import kr.hirest.velocityplayersync.config.DuplicateLoginAction
import kr.hirest.velocityplayersync.model.GlobalPlayer
import kr.hirest.velocityplayersync.player
import kotlin.test.Test
import kotlin.test.assertEquals

class DuplicateSessionsTest {

    /** [joinedAtRedis] 가 null 이면 이 값을 모르는 이전 버전 프록시 */
    private fun steve(proxyId: String, joinedAtRedis: Long?, joinedAt: Long = 0) =
        player("Steve", proxyId, joinedAt = joinedAt).copy(joinedAtRedis = joinedAtRedis)

    private fun remote(player: GlobalPlayer, heartbeat: Long) = DuplicateSessions.Remote(player, heartbeat)

    private fun DuplicateSessions.check(local: GlobalPlayer?, vararg remotes: DuplicateSessions.Remote): Int =
        confirm({ uuid -> local?.takeIf { it.uuid == uuid } }, remotes.toList()).size

    @Test
    fun `KICK_OLD ends the older session and only after seeing the duplicate twice in a row`() {
        val sessions = DuplicateSessions(DuplicateLoginAction.KICK_OLD)
        val local = steve("a", 1000)
        assertEquals(0, sessions.check(local, remote(steve("b", 2000), 10)))
        assertEquals(0, sessions.check(local), "한 번 빠지면 처음부터 다시 센다")
        assertEquals(0, sessions.check(local, remote(steve("b", 2000), 20)))
        assertEquals(1, sessions.check(local, remote(steve("b", 2000), 30)))
    }

    @Test
    fun `KICK_OLD keeps the newer session`() {
        val sessions = DuplicateSessions(DuplicateLoginAction.KICK_OLD)
        repeat(3) { assertEquals(0, sessions.check(steve("a", 2000), remote(steve("b", 1000), it * 10L))) }
    }

    @Test
    fun `DENY_NEW ends the newer session and keeps the older one`() {
        val newer = DuplicateSessions(DuplicateLoginAction.DENY_NEW)
        assertEquals(0, newer.check(steve("a", 2000), remote(steve("b", 1000), 10)))
        assertEquals(1, newer.check(steve("a", 2000), remote(steve("b", 1000), 20)))
        val older = DuplicateSessions(DuplicateLoginAction.DENY_NEW)
        repeat(3) { assertEquals(0, older.check(steve("a", 1000), remote(steve("b", 2000), it * 10L))) }
    }

    @Test
    fun `the clock of the proxies does not matter`() {
        // a 의 시계가 1시간 빨라 joinedAt 만 보면 a 가 더 늦게 들어온 것처럼 보인다.
        val sessions = DuplicateSessions(DuplicateLoginAction.KICK_OLD)
        val local = steve("a", 1000, joinedAt = 3_601_000)
        sessions.check(local, remote(steve("b", 2000, joinedAt = 2000), 10))
        assertEquals(1, sessions.check(local, remote(steve("b", 2000, joinedAt = 2000), 20)))
    }

    @Test
    fun `a proxy without a new heartbeat proves nothing`() {
        // b 가 죽었고 키만 아직 만료되지 않았다.
        val sessions = DuplicateSessions(DuplicateLoginAction.KICK_OLD)
        repeat(3) { assertEquals(0, sessions.check(steve("a", 1000), remote(steve("b", 2000), 10))) }
        assertEquals(1, sessions.check(steve("a", 1000), remote(steve("b", 2000), 20)))
    }

    @Test
    fun `a new session on either side starts the count again`() {
        val sessions = DuplicateSessions(DuplicateLoginAction.KICK_OLD)
        assertEquals(0, sessions.check(steve("a", 1000), remote(steve("b", 2000), 10)))
        assertEquals(0, sessions.check(steve("a", 1500), remote(steve("b", 2000), 20)))
        assertEquals(0, sessions.check(steve("a", 1500), remote(steve("b", 2500), 30)))
        assertEquals(1, sessions.check(steve("a", 1500), remote(steve("b", 2500), 40)))
    }

    @Test
    fun `sessions without a Redis join time are left alone`() {
        val sessions = DuplicateSessions(DuplicateLoginAction.KICK_OLD)
        repeat(3) { assertEquals(0, sessions.check(steve("a", 1000), remote(steve("old", null, joinedAt = 2000), it * 10L))) }
        repeat(3) { assertEquals(0, sessions.check(steve("a", null), remote(steve("b", 2000), it * 10L))) }
    }

    @Test
    fun `equal join times end exactly one of the two sessions`() {
        for (action in DuplicateLoginAction.entries) {
            val onA = DuplicateSessions(action)
            val onB = DuplicateSessions(action)
            val kicks = (1L..2L).sumOf {
                onA.check(steve("a", 1000), remote(steve("b", 1000), it)) + onB.check(steve("b", 1000), remote(steve("a", 1000), it))
            }
            assertEquals(1, kicks, "$action")
        }
    }
}
