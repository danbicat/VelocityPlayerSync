package kr.hirest.velocityplayersync.sync

import kr.hirest.velocityplayersync.config.DuplicateLoginAction
import kr.hirest.velocityplayersync.model.GlobalPlayer
import java.util.UUID

/**
 * 이 프록시와 다른 프록시에 함께 남아 있는 계정 가운데 이 프록시 쪽을 끊어야 하는 것을 가려낸다.
 *
 * 두 프록시가 같은 값([GlobalPlayer.joinedAtRedis], 같으면 proxyId)을 비교하므로 둘 중 정확히 한쪽만 끊는다.
 * 옮겨 가는 중이거나 상대 프록시가 이미 죽은 경우를 피하려고, 같은 두 접속이 연속으로 보이고
 * 그 사이 상대 프록시가 하트비트를 새로 남겼을 때만 확정한다.
 */
internal class DuplicateSessions(private val action: DuplicateLoginAction) {

    /** @param heartbeat [player] 가 있는 프록시의 마지막 하트비트 시각 */
    data class Remote(val player: GlobalPlayer, val heartbeat: Long)

    private data class SessionPair(val uuid: UUID, val localJoinedAt: Long?, val remoteProxy: String, val remoteJoinedAt: Long?)

    /** 직전 확인에서 본 중복 → 처음 봤을 때 상대 프록시의 하트비트 */
    private var seen: Map<SessionPair, Long> = emptyMap()

    /**
     * 전체 동기화 때마다 [remotes] 전부를 넘겨 부른다.
     *
     * @return 끊어야 하는 이 프록시의 플레이어
     */
    fun confirm(local: (UUID) -> GlobalPlayer?, remotes: List<Remote>): List<GlobalPlayer> {
        val next = HashMap<SessionPair, Long>()
        val confirmed = LinkedHashMap<UUID, GlobalPlayer>()
        for ((remote, heartbeat) in remotes) {
            val mine = local(remote.uuid) ?: continue
            if (!shouldEnd(mine, remote)) continue
            val pair = SessionPair(mine.uuid, mine.joinedAtRedis, remote.proxyId, remote.joinedAtRedis)
            val first = seen[pair]
            if (first != null && heartbeat > first) confirmed[mine.uuid] = mine else next[pair] = first ?: heartbeat
        }
        seen = next
        return confirmed.values.toList()
    }

    private fun shouldEnd(mine: GlobalPlayer, remote: GlobalPlayer): Boolean {
        // 이전 버전 프록시는 이 값을 보내지 않는다. 시계가 다를 수 있어 순서를 믿을 수 없으므로 그대로 둔다.
        val mineAt = mine.joinedAtRedis ?: return false
        val remoteAt = remote.joinedAtRedis ?: return false
        val mineIsOlder = if (mineAt != remoteAt) mineAt < remoteAt else mine.proxyId < remote.proxyId
        return when (action) {
            DuplicateLoginAction.KICK_OLD -> mineIsOlder
            DuplicateLoginAction.DENY_NEW -> !mineIsOlder
        }
    }
}
