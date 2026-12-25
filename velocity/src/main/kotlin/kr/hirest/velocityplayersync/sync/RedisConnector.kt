package kr.hirest.velocityplayersync.sync

import kr.hirest.velocityplayersync.config.RedisSettings
import org.apache.commons.pool2.impl.GenericObjectPoolConfig
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisClientConfig
import redis.clients.jedis.JedisPool
import redis.clients.jedis.util.JedisURIHelper
import java.net.URI
import java.time.Duration

/**
 * Jedis 연결 풀. 만들 때는 연결하지 않고, 처음 쓸 때 연결한다.
 *
 * Jedis 8 은 JedisPool 대신 RedisClient 를 권하지만, RedisClient 에는 하트비트 시각에 쓰는
 * TIME 명령이 없어 JedisPool 을 그대로 쓴다.
 */
@Suppress("DEPRECATION")
class RedisConnector(private val settings: RedisSettings) : AutoCloseable {

    // 이 예외 메시지는 로그에 남는다. URL 에 비밀번호가 들어 있으므로 입력값을 메시지에 넣지 않는다.
    // URI.create 자신의 메시지에도 입력 전체가 들어간다.
    private val uri: URI = try {
        URI.create(settings.url)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException(INVALID_URL)
    }.also {
        require(JedisURIHelper.isValid(it)) { INVALID_URL }
    }
    private val address: HostAndPort = JedisURIHelper.getHostAndPort(uri)

    private val pool = JedisPool(
        GenericObjectPoolConfig<Jedis>().apply {
            maxTotal = 16
            maxIdle = 8
            minIdle = 0
            testWhileIdle = true
            setMaxWait(Duration.ofMillis(settings.timeoutMs.toLong()))
            // 재배치된 commons-pool2 가 JMX 에 등록되면 리로드할 때 이름이 겹칠 수 있다.
            jmxEnabled = false
        },
        address,
        clientConfig(socketTimeoutMs = settings.timeoutMs),
    )

    fun <T> use(block: (Jedis) -> T): T = pool.resource.use(block)

    /**
     * Pub/Sub 전용 연결. 구독 중에 [idleTimeoutMs] 동안 아무것도 받지 못하면 끊긴 것으로 보고 예외를 던진다.
     * 호출하는 쪽이 그보다 자주 Redis 의 응답을 끌어내야 한다.
     */
    fun openSubscriber(idleTimeoutMs: Int): Jedis =
        Jedis(address, clientConfig(socketTimeoutMs = settings.timeoutMs, blockingTimeoutMs = idleTimeoutMs))

    private fun clientConfig(socketTimeoutMs: Int, blockingTimeoutMs: Int = 0): JedisClientConfig =
        DefaultJedisClientConfig.builder()
            .connectionTimeoutMillis(settings.timeoutMs)
            .socketTimeoutMillis(socketTimeoutMs)
            .blockingSocketTimeoutMillis(blockingTimeoutMs)
            .user(JedisURIHelper.getUser(uri))
            .password(JedisURIHelper.getPassword(uri))
            .database(if (JedisURIHelper.hasDbIndex(uri)) JedisURIHelper.getDBIndex(uri) else 0)
            .ssl(JedisURIHelper.isRedisSSLScheme(uri))
            .clientName("VelocityPlayerSync")
            // Jedis(JedisPool)는 RESP2 만 쓴다. 자동 협상을 켜 두면 연결할 때마다 경고를 남긴다.
            .autoNegotiateProtocol(false)
            .build()

    override fun close() {
        pool.close()
    }

    private companion object {
        const val INVALID_URL = "redis.url 을 해석할 수 없습니다. 형식과 비밀번호 특수문자의 URL 인코딩을 확인하세요."
    }
}
