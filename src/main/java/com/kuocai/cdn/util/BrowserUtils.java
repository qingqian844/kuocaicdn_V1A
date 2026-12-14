package com.kuocai.cdn.util;

import com.google.common.net.InetAddresses;
import net.dreamlu.mica.ip2region.core.Ip2regionSearcher;
import net.dreamlu.mica.ip2region.core.IpInfo;
import java.util.HashMap;
import java.util.Map;
import cn.hutool.http.useragent.UserAgent;
import cn.hutool.http.useragent.UserAgentUtil;
import cn.hutool.json.JSONObject;

import javax.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;

/**
 * 浏览器工具类
 *
 * @author XUEW
 * @date 下午9:03 2023/2/12
 */
public class BrowserUtils {

    private static final String UNKNOWN = "unknown";

    /**
     * The servlet container supplies the effective peer. A deployment that needs the original
     * client address must configure its trusted proxy boundary there. Never resolve the server
     * name or accept an address directly from an HTTP header in the application.
     */
    public static String getIp(HttpServletRequest request) {
        String peer = request == null ? null : request.getRemoteAddr();
        if (peer == null || peer.length() > 45 || peer.indexOf('%') >= 0
                || !InetAddresses.isInetAddress(peer)) return UNKNOWN;
        return InetAddresses.toAddrString(InetAddresses.forString(peer));
    }

    /** The bundled regional index is for public IPv4 addresses only. */
    public static boolean supportsRegionLookup(String value) {
        if (value == null || value.length() > 15 || value.indexOf(':') >= 0
                || !InetAddresses.isInetAddress(value)) return false;
        InetAddress ip = InetAddresses.forString(value);
        if (ip.isAnyLocalAddress() || ip.isLoopbackAddress() || ip.isLinkLocalAddress()
                || ip.isSiteLocalAddress() || ip.isMulticastAddress()) return false;
        byte[] bytes = ip.getAddress();
        int a = bytes[0] & 255, b = bytes[1] & 255, c = bytes[2] & 255;
        return a > 0 && a < 224 && !(a == 100 && b >= 64 && b < 128)
                && !(a == 192 && b == 0 && (c == 0 || c == 2))
                && !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100)))
                && !(a == 203 && b == 0 && c == 113);
    }

    /** Compatibility entry for callers outside the login service. No external fallback. */
    public static Map<String, Object> getIpInfo(String ip) {
        if (!supportsRegionLookup(ip)) return null;
        try {
            return getIpInfo(ip, cn.hutool.extra.spring.SpringUtil.getBean(Ip2regionSearcher.class));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Optional local enrichment. Never transmit a login address to an external service. */
    public static Map<String, Object> getIpInfo(String ip, Ip2regionSearcher ip2regionSearcher) {
        if (ip2regionSearcher == null || !supportsRegionLookup(ip)) return null;
        IpInfo region = ip2regionSearcher.memorySearch(ip);
        if (region == null) return null;
        Map<String, Object> values = new HashMap<>();
        values.put("country", regionLabel(region.getCountry()));
        values.put("city", regionLabel(region.getCity()));
        values.put("districts", "未知");
        return values;
    }

    private static String regionLabel(String value) {
        if (value == null || value.trim().isEmpty() || "0".equals(value.trim()) || value.length() > 64) {
            return "未知";
        }
        return value.trim();
    }

    /**
     * 获取浏览器相关信息
     */
    public static JSONObject getBrowser(HttpServletRequest request) {
        String browser = request.getHeader("User-Agent");
        UserAgent ua = UserAgentUtil.parse(browser);
        String browserType = ua.getBrowser().toString();
        String version = ua.getVersion();
        String engine = ua.getEngine().toString();
        String engineVersion = ua.getEngineVersion();
        String os = ua.getOs().toString();
        String platform = ua.getPlatform().toString();
        Integer mobile = ua.isMobile() ? 1 : 0;
        JSONObject json = new JSONObject();
        json.set("browserType", browserType).set("platform", platform).set("mobile", mobile).set("os", os).set("platform", platform).set("version", version)
                .set("engine", engine).set("engineVersion", engineVersion);
        return json;
    }

    public static String getDomainByUrl(String url) throws URISyntaxException {
        URI uri = new URI(url);
        String domain = uri.getHost();
//        if (domain.startsWith("www.")) {
//            domain = domain.substring(4);
//        }
        return domain;
    }
}
