package io.github.tursom.turntf.java;

/**
 * 当前实时会话的登录快照。重连凭据仅供 WS/UDS 登录，不能用于 HTTP Bearer。
 *
 * @param user 登录用户
 * @param protocolVersion 已核对的 wire epoch
 * @param sessionRef 当前连接的会话引用
 * @param reconnectToken 每次成功认证轮换的短期凭据；旧服务端可返回空串
 * @param reconnectTokenExpiresAtUnix 凭据到期时间，Unix 秒；0 表示未提供
 */
public record LoginInfo(User user, String protocolVersion, SessionRef sessionRef,
                        String reconnectToken, long reconnectTokenExpiresAtUnix) {
    /** 兼容旧构造；不提供重连凭据。 */
    public LoginInfo(User user, String protocolVersion, SessionRef sessionRef) {
        this(user, protocolVersion, sessionRef, "", 0);
    }

    /** 避免日志打印登录快照时泄露短期凭据。 */
    @Override public String toString() {
        return "LoginInfo[user=" + user + ", protocolVersion=" + protocolVersion
            + ", sessionRef=" + sessionRef + ", reconnectToken=<redacted>, reconnectTokenExpiresAtUnix="
            + reconnectTokenExpiresAtUnix + "]";
    }
}
