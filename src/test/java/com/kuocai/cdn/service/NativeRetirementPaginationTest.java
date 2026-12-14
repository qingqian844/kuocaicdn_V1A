package com.kuocai.cdn.service;

import com.kuocai.cdn.plugin.adapter.ProviderUsageStore;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Pure production page/proof validation. It does not fabricate SQL coverage, payment commits or final ACKs. */
class NativeRetirementPaginationTest {
    final long required=Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
    final long prepared=required+22L*86400000+1000,terminal=required+22L*86400000+NativeRetirementCoordinator.HOUR;
    NativeRetirementCoordinator.FinalityRequest request(Long settled,Long fixed){
        NativeRetirementCoordinator.PageRange page=NativeRetirementCoordinator.pageRange(required,settled,fixed);
        return new NativeRetirementCoordinator.FinalityRequest("retirement","fingerprint",1,9,"plugin:fixture:cdn",55,"resource","self_hosted_mainland","self-hosted",prepared,required,"UTC","{}",Collections.emptyList(),page.start,page.endLimit,fixed==null?-1:fixed,fixed==null?null:"native-source",fixed==null?null:"drain-epoch");
    }
    Map<String,String> digests(long start,long end){Map<String,String> values=new HashMap<>();for(long at=start;at<end;at+=NativeRetirementCoordinator.HOUR)values.put(at+":"+(at+NativeRetirementCoordinator.HOUR),ProviderUsageStore.hash("test-planning-digest:"+at));return values;}
    NativeRetirementCoordinator.NativeFinalUsageProof proof(long start,long end,long through,String owner,String epoch){return new NativeRetirementCoordinator.NativeFinalUsageProof("retirement","fingerprint",owner,"page-proof",epoch,start,end,through,digests(start,end));}
    @Test void lifetimeLongerThanSevenDaysPlansOnlyContinuousBoundedPages(){
        Long cursor=null,fixed=null;int pages=0;
        do{
            NativeRetirementCoordinator.FinalityRequest next=request(cursor,fixed);
            assertEquals(cursor==null?required:cursor.longValue(),next.pageStart);
            long end=Math.min(next.pageEndLimit,terminal);assertTrue(end-next.pageStart<=NativeRetirementCoordinator.MAX_PAGE);
            NativeRetirementCoordinator.NativeFinalUsageProof candidate=proof(next.pageStart,end,terminal,"native-source","drain-epoch");
            assertTrue(NativeRetirementCoordinator.validProof(next,candidate,terminal));
            // Cursor advancement here models only the page planner; actual SQL requires independently verified receipts.
            cursor=end;fixed=terminal;pages++;
        }while(cursor<terminal);
        assertEquals(4,pages);assertEquals(terminal,cursor.longValue());
        NativeRetirementCoordinator.FinalityRequest last=request(cursor,fixed);
        assertTrue(NativeRetirementCoordinator.validProof(last,proof(terminal,terminal,terminal,"native-source","drain-epoch"),terminal));
    }
    @Test void skippingAheadOrReturningMoreThanSevenDaysIsRejected(){
        NativeRetirementCoordinator.FinalityRequest next=request(required+NativeRetirementCoordinator.MAX_PAGE,terminal);
        assertFalse(NativeRetirementCoordinator.validProof(next,proof(next.pageStart+NativeRetirementCoordinator.HOUR,next.pageEndLimit,terminal,"native-source","drain-epoch"),terminal));
        assertFalse(NativeRetirementCoordinator.validProof(next,proof(next.pageStart,next.pageEndLimit+NativeRetirementCoordinator.HOUR,terminal,"native-source","drain-epoch"),terminal));
        assertFalse(NativeRetirementCoordinator.validProof(next,proof(required,next.pageEndLimit,terminal,"native-source","drain-epoch"),terminal));
    }
    @Test void finalEndpointSourceAndDrainEpochCannotChangeBetweenPages(){
        NativeRetirementCoordinator.FinalityRequest next=request(required+NativeRetirementCoordinator.MAX_PAGE,terminal);long end=next.pageStart+NativeRetirementCoordinator.HOUR;
        assertFalse(NativeRetirementCoordinator.validProof(next,proof(next.pageStart,end,terminal+NativeRetirementCoordinator.HOUR,"native-source","drain-epoch"),terminal+NativeRetirementCoordinator.HOUR));
        assertFalse(NativeRetirementCoordinator.validProof(next,proof(next.pageStart,end,terminal,"other-source","drain-epoch"),terminal));
        assertFalse(NativeRetirementCoordinator.validProof(next,proof(next.pageStart,end,terminal,"native-source","new-epoch"),terminal));
    }
    @Test void eachPageRequiresExactlyOneDigestPerContiguousNativeHour(){
        NativeRetirementCoordinator.FinalityRequest next=request(null,null);long end=next.pageStart+2*NativeRetirementCoordinator.HOUR;Map<String,String> values=digests(next.pageStart,end);
        values.remove(next.pageStart+":"+(next.pageStart+NativeRetirementCoordinator.HOUR));
        assertFalse(NativeRetirementCoordinator.validProof(next,new NativeRetirementCoordinator.NativeFinalUsageProof("retirement","fingerprint","native-source","page-proof","drain-epoch",next.pageStart,end,terminal,values),terminal));
        values=digests(next.pageStart,end);values.put("unrelated-window",ProviderUsageStore.hash("extra"));
        assertFalse(NativeRetirementCoordinator.validProof(next,new NativeRetirementCoordinator.NativeFinalUsageProof("retirement","fingerprint","native-source","page-proof","drain-epoch",next.pageStart,end,terminal,values),terminal));
    }
    @Test void emptyPageIsOnlyForPersistedTerminalRevalidationAndCannotJumpWatermark(){
        NativeRetirementCoordinator.FinalityRequest first=request(null,null);
        assertFalse(NativeRetirementCoordinator.validProof(first,proof(required,required,terminal,"native-source","drain-epoch"),terminal));
        NativeRetirementCoordinator.FinalityRequest partial=request(required+NativeRetirementCoordinator.MAX_PAGE,terminal);
        assertFalse(NativeRetirementCoordinator.validProof(partial,proof(partial.pageStart,partial.pageStart,terminal,"native-source","drain-epoch"),terminal));
        assertThrows(IllegalStateException.class,()->request(terminal+NativeRetirementCoordinator.HOUR,terminal));
        assertThrows(IllegalStateException.class,()->NativeRetirementCoordinator.pageRange(-1,null,null));
    }
}
