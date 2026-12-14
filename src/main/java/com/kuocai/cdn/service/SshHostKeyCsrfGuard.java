package com.kuocai.cdn.service;
import javax.servlet.http.HttpSession;
import javax.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** Per-session synchronizer token for the SSH operation endpoints. */
public final class SshHostKeyCsrfGuard {
 private static final String KEY=SshHostKeyCsrfGuard.class.getName()+".token";
 private static final SecureRandom RANDOM=new SecureRandom();
 private SshHostKeyCsrfGuard(){}
 public static String issue(HttpSession session) {
  if(session==null)throw new IllegalArgumentException("session required");
  synchronized(session){
   Object current=session.getAttribute(KEY);if(current instanceof String)return (String)current;
   byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);String token=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
   session.setAttribute(KEY,token);return token;
  }
 }
 public static boolean sameOrigin(HttpServletRequest request) {
  if(request==null)return false;
  String origin=request.getHeader("Origin");if(origin==null || origin.isEmpty())return true;
  String host=request.getHeader("Host");if(host==null || host.isEmpty())return false;
  String scheme=request.getHeader("X-Forwarded-Proto");if(scheme==null || scheme.isEmpty())scheme=request.getScheme();
  if(!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))return false;
  try {
   URI actual=new URI(origin), expected=new URI(scheme+"://"+host);
   if(actual.getHost()==null || expected.getHost()==null || actual.getRawUserInfo()!=null || expected.getRawUserInfo()!=null ||
      actual.getRawQuery()!=null || actual.getRawFragment()!=null || expected.getRawQuery()!=null || expected.getRawFragment()!=null ||
      (actual.getRawPath()!=null && !actual.getRawPath().isEmpty()) || (expected.getRawPath()!=null && !expected.getRawPath().isEmpty())) return false;
   if(!scheme.equalsIgnoreCase(actual.getScheme()) || !actual.getHost().equalsIgnoreCase(expected.getHost()))return false;
   int defaultPort="https".equalsIgnoreCase(scheme)?443:80;
   return (actual.getPort()<0?defaultPort:actual.getPort())==(expected.getPort()<0?defaultPort:expected.getPort());
  } catch(Exception e){return false;}
 }
 public static boolean verify(HttpSession session,String candidate) {
  if(session==null || candidate==null || candidate.length()!=43)return false;
  Object expected=session.getAttribute(KEY);
  return expected instanceof String && MessageDigest.isEqual(((String)expected).getBytes(StandardCharsets.US_ASCII),candidate.getBytes(StandardCharsets.US_ASCII));
 }
}
