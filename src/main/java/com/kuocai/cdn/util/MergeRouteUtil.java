package com.kuocai.cdn.util;

import com.kuocai.cdn.config.SystemConfig;
import com.kuocai.cdn.enumeration.domainmerage.route.CdnOperationRoute;
import com.kuocai.cdn.vo.MergeCdnApiConfigVo;
import java.time.LocalDateTime;

/** The settings form, initial DNS provisioning and the hourly worker share one rule. */
public class MergeRouteUtil {
    private static int hours(String input) {
        if (input == null || input.isEmpty()) return 0;
        int bits = 0;
        for (String value : input.split(";", -1)) {
            if (!value.matches("0?[0-9]|1[0-9]|2[0-3]")) return 0;
            bits |= 1 << Integer.parseInt(value);
        }
        return bits;
    }

    public static String validationError(MergeCdnApiConfigVo config) {
        if (config == null) return "请配置两家厂商的生效时段";
        int huawei = hours(config.getHuaweiWorkHours());
        int volcanic = hours(config.getVolcanicWorkHours());
        if (huawei == 0 || volcanic == 0) return "请为两家厂商分别填写 0 到 23 的小时数，用英文分号分隔";
        if ((huawei & volcanic) != 0) return "两家厂商的生效时段不能重叠";
        return null;
    }

    public static CdnOperationRoute routeAt(MergeCdnApiConfigVo config, int hour) {
        if (config == null || hour < 0 || hour > 23) return null;
        int huawei = hours(config.getHuaweiWorkHours());
        int volcanic = hours(config.getVolcanicWorkHours());
        if (huawei == 0 || volcanic == 0 || (huawei & volcanic) != 0) return null;
        int bit = 1 << hour;
        if ((huawei & bit) != 0) return CdnOperationRoute.HUAWEI;
        if ((volcanic & bit) != 0) return CdnOperationRoute.VOLCENGINE;
        return null;
    }

    public static CdnOperationRoute getCurrentRoute() {
        return routeAt(SystemConfig.mergeCdnApiConfig, LocalDateTime.now().getHour());
    }
}
