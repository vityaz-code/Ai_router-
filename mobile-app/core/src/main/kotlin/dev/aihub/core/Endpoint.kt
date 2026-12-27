package dev.aihub.core

import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Адрес gateway. HTTP разрешён только внутри частной сети: там трафик шифрует VPN.
 * Для публичного адреса нужен HTTPS, иначе токен уйдёт открытым текстом.
 */
class Endpoint private constructor(val url: HttpUrl) {
    val isLoopback: Boolean
        get() = url.host == "localhost" || isIpLiteral(url.host) && InetAddress.getByName(url.host).isLoopbackAddress

    /** Имя могло бы указывать на публичный адрес, поэтому для HTTP проверяется и результат DNS. */
    fun dns(delegate: Dns = Dns.SYSTEM): Dns = Dns { host ->
        val addresses = delegate.lookup(host)
        if (!url.isHttps && !addresses.all(::isPrivate)) {
            throw InsecureEndpoint("$host указывает на публичный адрес: нужен https или адрес внутри VPN")
        }
        addresses
    }

    override fun toString() = url.toString().removeSuffix("/")

    companion object {
        fun parse(text: String): Endpoint {
            val raw = text.trim()
            require(raw.isNotEmpty()) { "Укажи адрес gateway" }
            val url = (if ("://" in raw) raw else "http://$raw").toHttpUrlOrNull()
            requireNotNull(url) { "Адрес не распознан. Пример: http://100.64.0.1:8080" }
            require(url.username.isEmpty() && url.password.isEmpty()) { "Логин и пароль в адресе не нужны" }
            require(url.encodedPath == "/" && url.query == null && url.fragment == null) {
                "Нужен только адрес и порт, без пути"
            }
            if (!url.isHttps && isIpLiteral(url.host)) {
                require(isPrivate(InetAddress.getByName(url.host))) {
                    "Это публичный адрес: укажи адрес внутри VPN или https"
                }
            }
            return Endpoint(url)
        }
    }
}

class InsecureEndpoint(message: String) : IOException(message)

private val IPV4 = Regex("""\d+\.\d+\.\d+\.\d+""")

/** HttpUrl уже привёл адрес к каноническому виду, IPv6 - без скобок. */
private fun isIpLiteral(host: String) = ':' in host || IPV4.matches(host)

internal fun isPrivate(address: InetAddress): Boolean {
    val bytes = address.address.map { it.toInt() and 0xff }
    if (address.isLoopbackAddress) return true
    if (address is Inet6Address) return bytes[0] and 0xfe == 0xfc // fc00::/7, в том числе Tailscale
    return address.isSiteLocalAddress || // 10/8, 172.16/12, 192.168/16
        bytes[0] == 100 && bytes[1] in 64..127 // 100.64/10: Tailscale
}
