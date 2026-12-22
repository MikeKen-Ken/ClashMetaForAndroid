package com.github.kr328.clash.core.model

import android.os.Parcel
import android.os.Parcelable
import com.github.kr328.clash.core.util.Parcelizer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ConfigurationOverride(
    @SerialName("port")
    var httpPort: Int? = null,

    @SerialName("socks-port")
    var socksPort: Int? = null,

    @SerialName("redir-port")
    var redirectPort: Int? = null,

    @SerialName("tproxy-port")
    var tproxyPort: Int? = null,

    @SerialName("mixed-port")
    var mixedPort: Int? = null,

    /** LAN share port. `mixed-port` overrides are ignored, so this key is applied on its own. */
    @SerialName("cfa-lan-port")
    var cfaLanPort: Int? = null,

    @SerialName("authentication")
    var authentication: List<String>? = null,

    @SerialName("allow-lan")
    var allowLan: Boolean? = null,

    @SerialName("bind-address")
    var bindAddress: String? = null,

    @SerialName("mode")
    var mode: TunnelState.Mode? = null,

    @SerialName("log-level")
    var logLevel: LogMessage.Level? = null,

    @SerialName("ipv6")
    var ipv6: Boolean? = null,

    @SerialName("external-controller")
    var externalController: String? = null,

    @SerialName("external-controller-tls")
    var externalControllerTLS: String? = null,

    @SerialName("external-controller-cors")
    var externalControllerCors: ExternalControllerCors = ExternalControllerCors(),

    @SerialName("secret")
    var secret: String? = null,

    @SerialName("hosts")
    var hosts: Map<String, String>? = null,

    @SerialName("unified-delay")
    var unifiedDelay: Boolean? = null,

    @SerialName("geodata-mode")
    var geodataMode: Boolean? = null,

    @SerialName("tcp-concurrent")
    var tcpConcurrent: Boolean? = null,

    @SerialName("find-process-mode")
    var findProcessMode: FindProcessMode? = null,

    @SerialName("dns")
    val dns: Dns = Dns(),

    @SerialName("clash-for-android")
    val app: App = App(),

    @SerialName("sniffer")
    val sniffer: Sniffer = Sniffer(),

    @SerialName("tun")
    val tun: Tun = Tun(),

    @SerialName("geox-url")
    val geoxurl: GeoXUrl = GeoXUrl(),

    /** Proxy group name -> selected node name; applied after config load so selection persists. */
    @SerialName("proxy-selections")
    var proxySelections: Map<String, String>? = null,

    @SerialName("proxy-ads-block")
    var proxyAdsBlock: Boolean? = null,

    @SerialName("proxy-delay-test-timeout-ms")
    var proxyDelayTestTimeoutMs: Int? = null,

    /** 与主界面延迟测速并发一致，写入 session 供核心订阅健康检查与默认组测速使用。 */
    @SerialName("proxy-delay-test-concurrency")
    var proxyDelayTestConcurrency: Int? = null,

    /** 可选：按间隔只测当前节点。默认关闭。与桌面自动延迟检测同一开关。 */
    @SerialName("auto-delay-detection")
    var autoDelayDetection: Boolean? = null,

    @SerialName("auto-delay-detection-interval-minutes")
    var autoDelayDetectionIntervalMinutes: Int? = null,

    /** Android-local Tailscale coexistence override (populated into Session only; never persisted to override.json). */
    @SerialName("cfa-tailscale")
    val tailscale: Tailscale = Tailscale(),
) : Parcelable {
    @Serializable
    data class Tailscale(
        @SerialName("enabled")
        var enabled: Boolean? = null,

        @SerialName("hostname")
        var hostname: String? = null,

        @SerialName("auth-key")
        var authKey: String? = null,
    )
    @Serializable
    data class Dns(
        @SerialName("enable")
        var enable: Boolean? = null,

        @SerialName("prefer-h3")
        var preferH3: Boolean? = null,

        @SerialName("listen")
        var listen: String? = null,

        @SerialName("ipv6")
        var ipv6: Boolean? = null,

        @SerialName("use-hosts")
        var useHosts: Boolean? = null,

        @SerialName("enhanced-mode")
        var enhancedMode: DnsEnhancedMode? = null,

        @SerialName("nameserver")
        var nameServer: List<String>? = null,

        @SerialName("fallback")
        var fallback: List<String>? = null,

        @SerialName("default-nameserver")
        var defaultServer: List<String>? = null,

        @SerialName("fake-ip-filter")
        var fakeIpFilter: List<String>? = null,

        @SerialName("fake-ip-filter-mode")
        var fakeIPFilterMode: FilterMode? = null,

        @SerialName("fallback-filter")
        val fallbackFilter: DnsFallbackFilter = DnsFallbackFilter(),

        @SerialName("nameserver-policy")
        var nameserverPolicy: Map<String, String>? = null,
    )

    @Serializable
    data class DnsFallbackFilter(
        @SerialName("geoip")
        var geoIp: Boolean? = null,

        @SerialName("geoip-code")
        var geoIpCode: String? = null,

        @SerialName("ipcidr")
        var ipcidr: List<String>? = null,

        @SerialName("domain")
        var domain: List<String>? = null,
    )

    @Serializable
    data class Tun(
        @SerialName("strict-route")
        var strictRoute: Boolean? = null,
    )

    @Serializable
    data class App(
        @SerialName("append-system-dns")
        var appendSystemDns: Boolean? = null,

        @SerialName("lan-blocked-devices")
        var lanBlockedDevices: List<String>? = null,

        /** 与电脑端 clash-for-android 字段对齐，便于配置往返与核心侧设备上限逻辑。 */
        @SerialName("lan-max-devices")
        var lanMaxDevices: Int? = null,

        @SerialName("lan-over-limit-action")
        var lanOverLimitAction: String? = null,

        @SerialName("lan-silent-threshold-seconds")
        var lanSilentThresholdSeconds: Int? = null,

        /** Stored separately from subscription profiles and prepended in rule mode. */
        @SerialName("temporary-rules")
        var temporaryRules: List<TemporaryRule>? = null,
    )

    @Serializable
    enum class FindProcessMode {
        @SerialName("off")
        Off,

        @SerialName("strict")
        Strict,

        @SerialName("always")
        Always,
    }
    @Serializable
    enum class DnsEnhancedMode {
        @SerialName("normal")
        None,

        @SerialName("redir-host")
        Mapping,

        @SerialName("fake-ip")
        FakeIp,
    }
    @Serializable
    enum class FilterMode {
        @SerialName("blacklist")
        BlackList,

        @SerialName("whitelist")
        WhiteList,

        @SerialName("rule")
        Rule,
    }

    @Serializable
    data class Sniffer(
        @SerialName("enable")
        var enable: Boolean? = null,

        @SerialName("sniff")
        var sniff: Sniff = Sniff(),

        @SerialName("force-dns-mapping")
        var forceDnsMapping: Boolean? = null,

        @SerialName("parse-pure-ip")
        var parsePureIp: Boolean? = null,

        @SerialName("override-destination")
        var overrideDestination: Boolean? = null,

        @SerialName("force-domain")
        var forceDomain: List<String>? = null,

        @SerialName("skip-domain")
        var skipDomain: List<String>? = null,

        @SerialName("skip-src-address")
        var skipSrcAddress: List<String>? = null,

        @SerialName("skip-dst-address")
        var skipDstAddress: List<String>? = null,
    )

    @Serializable
    data class GeoXUrl(
        @SerialName("geoip")
        var geoip: String? = null,

        @SerialName("mmdb")
        var mmdb: String? = null,

        @SerialName("geosite")
        var geosite: String? = null,
    )

    @Serializable
    data class ExternalControllerCors(
        @SerialName("allow-origins")
        var allowOrigins: List<String>? = null,

        @SerialName("allow-private-network")
        var allowPrivateNetwork: Boolean? = null,
    )

    @Serializable
    data class Sniff(
        @SerialName("HTTP")
        var http: ProtocolConig = ProtocolConig(),

        @SerialName("TLS")
        var tls: ProtocolConig = ProtocolConig(),

        @SerialName("QUIC")
        var quic: ProtocolConig = ProtocolConig(),
    )

    @Serializable
    data class ProtocolConig(
        @SerialName("ports")
        var ports: List<String>? = null,

        @SerialName("override-destination")
        var overrideDestination: Boolean? = null,
    )

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        Parcelizer.encodeToParcel(serializer(), parcel, this)
    }

    override fun describeContents(): Int {
        return 0
    }

    companion object CREATOR : Parcelable.Creator<ConfigurationOverride> {
        override fun createFromParcel(parcel: Parcel): ConfigurationOverride {
            return Parcelizer.decodeFromParcel(serializer(), parcel)
        }

        override fun newArray(size: Int): Array<ConfigurationOverride?> {
            return arrayOfNulls(size)
        }
    }
}
