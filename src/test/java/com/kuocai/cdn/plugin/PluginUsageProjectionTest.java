package com.kuocai.cdn.plugin;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.kuocai.cdn.entity.CdnDomain;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Author regression for QA-011. No native transport, database, vendor, billing or funds execution. */
class PluginUsageProjectionTest {
    static final List<String> BYTE_UNITS=Arrays.asList("B","KB","MB","GB","TB","PB","Bytes","Byte");
    static final Object[] BAD_NUMBERS={-1L,new BigDecimal("-0.001"),Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,Float.NaN,Float.POSITIVE_INFINITY,Float.NEGATIVE_INFINITY,null,"42",true,new JSONObject(),new JSONArray()};
    static JSONObject input(String metric,Object total){
        boolean bytes="bytes".equals(metric);JSONObject data=new JSONObject(),raw=new JSONObject(),summary=new JSONObject();summary.put(bytes?"access_flux_byte":"req_num",total);raw.put(bytes?"resource_summary":"visits_summary",summary);data.put(bytes?"Resource":"Visits",raw);return data;
    }
    static JSONObject raw(JSONObject data,String metric){return (JSONObject)data.get("bytes".equals(metric)?"Resource":"Visits");}
    static JSONObject withSeries(JSONObject data,String metric,Object series){JSONObject detail=new JSONObject();detail.put("bytes".equals(metric)?"flux":"req_num",series);raw(data,metric).put("bytes".equals(metric)?"resource_detail":"visits_detail",detail);return data;}
    static JSONObject map(Object unit,Object values){JSONObject result=new JSONObject();result.put("unit",unit);result.put("data",values);return result;}
    static JSONArray array(Object...values){return new JSONArray(Arrays.asList(values));}
    static JSONObject decode(JSONObject data,String metric){return PluginNativeBroker.usage(data,metric,"11","2026-01-01 00:00:00","2026-01-01 01:00:00");}

    @Test void summariesRejectNegativeNonFiniteMissingAndNonNumericValues(){
        for(String metric:Arrays.asList("bytes","requests"))for(Object value:BAD_NUMBERS)assertThrows(IllegalStateException.class,()->decode(input(metric,value),metric),metric+" summary "+String.valueOf(value));
        for(String metric:Arrays.asList("bytes","requests")){JSONObject data=input(metric,42);((JSONObject)raw(data,metric).get("bytes".equals(metric)?"resource_summary":"visits_summary")).clear();assertThrows(IllegalStateException.class,()->decode(data,metric));}
    }
    @Test void finiteZeroLargeIntegersAndDecimalsKeepPrecisionWithoutAdditionalRounding(){
        Object[] good={0L,new BigInteger("1844674407370955161600000000000000000001"),new BigDecimal("1.2345678901234567890001"),new BigDecimal("1E-400"),1.5f,1.5d,-0.0d};
        for(String metric:Arrays.asList("bytes","requests"))for(Object value:good){JSONObject result=decode(input(metric,value),metric);assertEquals(new BigDecimal(value.toString()).toString(),result.getString("value"));assertEquals("bytes".equals(metric)?"byte":"request",result.getString("unit"));assertEquals("original-native-billing",result.getString("billingAuthority"));}
    }
    @Test void byteSeriesPreserveOnlyExplicitKnownUnitsAndExactDecimalValues(){
        for(String unit:BYTE_UNITS){JSONObject result=decode(withSeries(input("bytes",1024L),"bytes",map(unit,array(0,new BigInteger("900719925474099312345"),new BigDecimal("0.12500")))),"bytes");JSONObject series=result.getJSONObject("series");assertEquals("byte",result.getString("unit"));assertEquals("1024",result.getString("value"));assertEquals(unit,series.getString("unit"));assertEquals(Arrays.asList("0","900719925474099312345","0.12500"),series.getJSONArray("values").toJavaList(String.class));}
    }
    @Test void requestSeriesAcceptNativeCountArraysOrExplicitRequestUnitAndRejectByteUnits(){
        JSONArray values=array(0,new BigInteger("900719925474099312345"),new BigDecimal("0.12500"));
        for(Object series:Arrays.asList(values,map("request",values))){JSONObject result=decode(withSeries(input("requests",42),"requests",series),"requests");assertEquals("request",result.getString("unit"));assertEquals("request",result.getJSONObject("series").getString("unit"));assertEquals(Arrays.asList("0","900719925474099312345","0.12500"),result.getJSONObject("series").getJSONArray("values").toJavaList(String.class));}
        for(String unit:BYTE_UNITS)assertThrows(IllegalStateException.class,()->decode(withSeries(input("requests",42),"requests",map(unit,array(42))),"requests"),unit);
    }
    @Test void everySeriesPointUsesTheSameFiniteNonnegativeNumberRules(){
        for(String metric:Arrays.asList("bytes","requests"))for(Object value:BAD_NUMBERS){Object series="bytes".equals(metric)?map("GB",array(1,value)):array(1,value);assertThrows(IllegalStateException.class,()->decode(withSeries(input(metric,42),metric,series),metric),metric+" series "+String.valueOf(value));}
        assertThrows(IllegalStateException.class,()->decode(withSeries(input("requests",42),"requests",map("request",array(Double.NaN))),"requests"));
    }
    @Test void missingUnitsFieldsAndWrongShapesCannotBeCoercedOrSilentlyDropped(){
        assertThrows(IllegalStateException.class,()->decode(null,"bytes"));assertThrows(IllegalStateException.class,()->decode(new JSONObject(),"bytes"));assertThrows(IllegalStateException.class,()->decode(input("bytes",42),"unknown"));
        for(String metric:Arrays.asList("bytes","requests")){
            String rawKey="bytes".equals(metric)?"Resource":"Visits",summaryKey="bytes".equals(metric)?"resource_summary":"visits_summary",detailKey="bytes".equals(metric)?"resource_detail":"visits_detail";
            for(Object bad:Arrays.asList("{}",array(42),42,Collections.singletonMap("data",42))){JSONObject a=input(metric,42);a.put(rawKey,bad);assertThrows(IllegalStateException.class,()->decode(a,metric));JSONObject b=input(metric,42);raw(b,metric).put(summaryKey,bad);assertThrows(IllegalStateException.class,()->decode(b,metric));JSONObject c=input(metric,42);raw(c,metric).put(detailKey,bad);assertThrows(IllegalStateException.class,()->decode(c,metric));}
            JSONObject absent=input(metric,42);raw(absent,metric).put(detailKey,new JSONObject());assertThrows(IllegalStateException.class,()->decode(absent,metric));
            JSONObject nullDetail=input(metric,42);raw(nullDetail,metric).put(detailKey,null);assertThrows(IllegalStateException.class,()->decode(nullDetail,metric));
            for(Object bad:Arrays.asList("[42]",42,true)){assertThrows(IllegalStateException.class,()->decode(withSeries(input(metric,42),metric,bad),metric));JSONObject labels=input(metric,42);raw(labels,metric).put("labels",bad);assertThrows(IllegalStateException.class,()->decode(labels,metric));}
            for(Object unit:Arrays.asList("","unknown","requests",42)){assertThrows(IllegalStateException.class,()->decode(withSeries(input(metric,42),metric,map(unit,array(42))),metric));}
            JSONObject missingUnit=new JSONObject();missingUnit.put("data",array(42));assertThrows(IllegalStateException.class,()->decode(withSeries(input(metric,42),metric,missingUnit),metric));
            JSONObject missingData=new JSONObject();missingData.put("unit","bytes".equals(metric)?"B":"request");assertThrows(IllegalStateException.class,()->decode(withSeries(input(metric,42),metric,missingData),metric));
            assertThrows(IllegalStateException.class,()->decode(withSeries(input(metric,42),metric,map("bytes".equals(metric)?"B":"request","[42]")),metric));
        }
        assertThrows(IllegalStateException.class,()->decode(withSeries(input("bytes",42),"bytes",array(42)),"bytes"));
    }
    @Test void summaryOnlyAndEmptyValidSeriesStayDistinctWithoutFabricatedZeroes(){
        for(String metric:Arrays.asList("bytes","requests")){JSONObject only=decode(input(metric,0),metric);assertEquals("0",only.getString("value"));assertFalse(only.containsKey("series"));assertFalse(only.containsKey("labels"));Object series="bytes".equals(metric)?map("B",array()):array();JSONObject empty=decode(withSeries(input(metric,0),metric,series),metric);assertEquals(0,empty.getJSONObject("series").getJSONArray("values").size());}
    }
    @Test void nativeUsageExecuteRejectsInvalidSelectedStatisticsAfterOriginalQuery(){
        for(String metric:Arrays.asList("bytes","requests"))for(Object nativeData:Arrays.asList(input(metric,-1L),input(metric,42).toJSONString(),array(42))){
            final int[] calls={0};PluginNativeBroker broker=new PluginNativeBroker(mock(PluginNativeRoutePolicy.class)){
                @Override protected JSONObject invokeNative(NativeSession session,String method,String path,Map<String,String> fields,JSONObject json){calls[0]++;assertEquals("GET",method);assertEquals("/CdnDomainStatistics/"+("bytes".equals(metric)?"queryResourceStatistics":"queryVisitsStatistics"),path);assertEquals("11",fields.get("domainId"));JSONObject response=new JSONObject();response.put("code","SUCCESS");response.put("data",nativeData);return response;}
            };
            CdnDomain domain=new CdnDomain();domain.setId(11L);JSONObject request=JSONObject.parseObject("{\"domainId\":\"11\",\"startTime\":\"2026-01-01 00:00:00\",\"endTime\":\"2026-01-01 01:00:00\"}");request.put("metric",metric);assertThrows(IllegalStateException.class,()->broker.execute("cdn.usage.read","usage.query",request,domain,null));assertEquals(1,calls[0]);
        }
    }
}
