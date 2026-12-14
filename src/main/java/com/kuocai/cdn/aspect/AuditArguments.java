package com.kuocai.cdn.aspect;
import com.alibaba.fastjson.JSONObject;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/** Formats sensitive operation details without retaining submitted credentials. */
public final class AuditArguments {
    private static final String TARGET = "com.kuocai.cdn.controller.rest.SysUserController";
    private static final String[] ADD_EXPECTED = {
        "java.lang.String", "java.lang.String", "java.lang.String",
        "java.lang.String", "java.lang.String", "java.lang.String",
        "java.lang.String", "java.lang.Long", "java.math.BigDecimal",
        "java.lang.Integer", "java.lang.Long", "java.lang.Integer",
        "org.springframework.web.multipart.MultipartFile"
    };
    private static final String[] UPDATE_EXPECTED = {
        "java.lang.Long", "java.lang.String", "java.lang.String", "java.lang.String",
        "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String",
        "java.lang.Long", "java.math.BigDecimal", "java.lang.String", "java.lang.Long",
        "java.lang.Integer", "org.springframework.web.multipart.MultipartFile", "java.lang.Long"
    };
    private AuditArguments() {}
    public static boolean configuration(Method method) {
        if (method == null) return false;
        String owner = org.springframework.util.ClassUtils.getUserClass(method.getDeclaringClass()).getName();
        return owner.equals("com.kuocai.cdn.controller.rest.SysConfigController")
                || owner.equals("com.kuocai.cdn.controller.rest.SetupController")
                || owner.equals("com.kuocai.cdn.controller.rest.VendorAccountController");
    }

    /** Authentication records contain identity fields, uploaded documents and operator notes. */
    public static boolean identity(Method method) {
        if (method == null) return false;
        String owner = org.springframework.util.ClassUtils.getUserClass(method.getDeclaringClass()).getName();
        return owner.equals("com.kuocai.cdn.controller.rest.RealNameAuthenticationController")
                || owner.equals("com.kuocai.cdn.controller.rest.FaceCertifyVerifyController")
                || owner.equals("com.kuocai.cdn.controller.redirect.AlipayAuthenticationRedirect")
                || owner.equals("com.kuocai.cdn.controller.system.PersonCenterPageController");
    }

    public static boolean profile(Method method) {
        if (method == null || !TARGET.equals(org.springframework.util.ClassUtils.getUserClass(
                method.getDeclaringClass()).getName())) return false;
        switch (method.getName()) {
            case "updateBaseInfo":
            case "updateUser":
            case "updateEmailVerify":
            case "updatePhoneVerify":
                return true;
            default:
                return false;
        }
    }

    public static boolean requiresRedaction(Method method) {
        if (configuration(method) || identity(method)) return true;
        if (method == null) return true;
        switch (method.getName()) {
            case "addUser":
            case "updateUser":
            case "registerUser":
            case "registerUserByEmail":
            case "updateBaseInfo":
            case "updatePwd":
            case "updateEmailVerify":
            case "updatePhoneVerify":
                return true;
            default:
                return false;
        }
    }

    public static boolean adminCreation(Method method) {
        return method != null && "addUser".equals(method.getName())
                && TARGET.equals(org.springframework.util.ClassUtils.getUserClass(method.getDeclaringClass()).getName());
    }

    /** Never pass credentials, profile strings, filenames or a user object into audit serialization. */
    public static String adminCreation(Long roleId, boolean attachment) {
        Map<String,Object> safe = new LinkedHashMap<>();
        safe.put("policy", "addUser-safe-v1");
        safe.put("argumentCount", ADD_EXPECTED.length);
        if (roleId != null) safe.put("roleIsStandard2", Long.valueOf(2L).equals(roleId));
        safe.put("avatarArgumentNonNull", attachment);
        return JSONObject.toJSONString(safe);
    }

    public static String serialize(Method method, Object[] args) {
        if (method == null) return "{\"policy\":\"unknown-method-redacted\"}";
        if (profile(method) && "updateBaseInfo".equals(method.getName())) {
            return "{\"policy\":\"profile-values-redacted\"}";
        }
        if (configuration(method)) return "{\"policy\":\"config-values-redacted\"}";
        if (identity(method)) return "{\"policy\":\"identity-inputs-redacted\"}";
        String name = method.getName();
        if (!requiresRedaction(method)) return JSONObject.toJSONString(args);
        if (!"addUser".equals(name) && !"updateUser".equals(name)) {
            return "{\"policy\":\"user-credential-operation-redacted\"}";
        }
        boolean update = "updateUser".equals(name);
        String[] expected = update ? UPDATE_EXPECTED : ADD_EXPECTED;
        boolean exactOwner = TARGET.equals(method.getDeclaringClass().getName());
        try {
            Map<String,Object> safe = new LinkedHashMap<>();
            safe.put("policy", update ? "updateUser-safe-v1" : "addUser-safe-v1");
            safe.put("argumentCount", args == null ? 0 : args.length);
            if (!exactOwner) {
                safe.put("ambiguousOwner", true);
                return JSONObject.toJSONString(safe);
            }
            Class<?>[] types = method.getParameterTypes();
            if (args == null || types.length != expected.length || args.length != expected.length) {
                safe.put("signatureMismatch", true);
                return JSONObject.toJSONString(safe);
            }
            for (int i = 0; i < expected.length; i++) {
                if (!expected[i].equals(types[i].getName())) {
                    safe.put("signatureMismatch", true);
                    return JSONObject.toJSONString(safe);
                }
            }
            // Never serialize strings, numbers supplied as arbitrary values, files or objects.
            // Record only booleans with bounded semantics.
            int roleIndex = update ? 8 : 7;
            int fileIndex = update ? 13 : 12;
            if (args[roleIndex] instanceof Long) safe.put("roleIsStandard2", (Long)args[roleIndex] == 2L);
            safe.put("avatarArgumentNonNull", args[fileIndex] != null);
            return JSONObject.toJSONString(safe);
        } catch (RuntimeException ex) {
            // Never log exception text or argument content on redaction failure.
            return "{\"policy\":\"user-operation-redaction-failed\"}";
        }
    }
}