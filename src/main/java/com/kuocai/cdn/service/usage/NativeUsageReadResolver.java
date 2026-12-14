package com.kuocai.cdn.service.usage;
import com.kuocai.cdn.service.NativeUsageCaptureService;
import java.util.*;
/** Implemented only by host SQL source owners. Resolution is by exact persisted ID, never a new window query. */
public interface NativeUsageReadResolver {
 boolean supports(String sourceNamespace);
 ResolvedFact resolveExact(String sourceFactId);
 HostSourceEvidence resolveEvidence(String evidenceRef,NativeUsageCaptureRequest.Target target,List<ResolvedFact> facts);
 final class ResolvedFact {
  public final NativeUsageCaptureService.FactValue fact;
  public ResolvedFact(NativeUsageCaptureService.FactValue fact){this.fact=Objects.requireNonNull(fact);}
 }
 final class HostSourceEvidence {
  public enum State { PROVIDER_ASSERTED, HOST_OBSERVED, LEGACY_UNPROVEN }
  public final String evidenceRef,profileId,evidenceDigest,birthExclusionEvidenceRef;
  public final long birthExclusionThrough;
  public final State state;
  public HostSourceEvidence(String ref,String profile,String digest,State state){this(ref,profile,digest,state,null,-1);}
  public HostSourceEvidence(String ref,String profile,String digest,State state,String birthEvidence,long birthThrough){this.evidenceRef=ref;this.profileId=profile;this.evidenceDigest=digest;this.state=Objects.requireNonNull(state);this.birthExclusionEvidenceRef=birthEvidence;this.birthExclusionThrough=birthThrough;}
 }
}
