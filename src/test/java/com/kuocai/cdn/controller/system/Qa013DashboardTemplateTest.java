package com.kuocai.cdn.controller.system;

import org.attoparser.config.ParseConfiguration;
import org.attoparser.simple.AbstractSimpleMarkupHandler;
import org.attoparser.simple.SimpleMarkupParser;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Parses the actual templates used by the original view; does not substitute a fixture or claim servlet rendering. */
class Qa013DashboardTemplateTest {
    static class Markup extends AbstractSimpleMarkupHandler {
        final List<String> active=new ArrayList<>(),comments=new ArrayList<>();
        void attributes(Map<String,String> values){if(values!=null)active.addAll(values.values());}
        @Override public void handleText(char[] text,int offset,int length,int line,int column){active.add(new String(text,offset,length));}
        @Override public void handleCDATASection(char[] text,int offset,int length,int line,int column){active.add(new String(text,offset,length));}
        @Override public void handleComment(char[] text,int offset,int length,int line,int column){comments.add(new String(text,offset,length));}
        @Override public void handleOpenElement(String name,Map<String,String> values,int line,int column){attributes(values);}
        @Override public void handleStandaloneElement(String name,Map<String,String> values,boolean minimized,int line,int column){attributes(values);}
        @Override public void handleAutoOpenElement(String name,Map<String,String> values,int line,int column){attributes(values);}
    }
    Markup parse(String path)throws Exception{
        InputStream stream=getClass().getResourceAsStream("/templates/"+path+".html");assertNotNull(stream,"Original template missing: "+path);
        Markup markup=new Markup();try(Reader reader=new InputStreamReader(stream,StandardCharsets.UTF_8)){new SimpleMarkupParser(ParseConfiguration.htmlConfiguration()).parse(reader,markup);}return markup;
    }
    @Test void onlyAnEmptyStateMayReferToTheOptionalDevice() throws Exception {
        Markup user = parse("user/dashboard");
        assertFalse(user.comments.stream().anyMatch(text -> text.contains("loginDevice")),
                "Thymeleaf can evaluate inline expressions inside ordinary HTML comments");
        List<String> deviceExpressions = new ArrayList<>();
        for (String value : user.active) {
            if (value.contains("loginDevice")) deviceExpressions.add(value);
        }
        assertEquals(Collections.singletonList("${loginDevice == null}"), deviceExpressions);
        assertTrue(user.active.stream().anyMatch(text -> text.contains("countStatistics")));
        assertTrue(user.active.stream().anyMatch(text -> text.contains("session.loginUser")));
    }

    @Test void dashboardUsesSharedFragmentsWithoutDeviceExpressions() throws Exception {
        Markup user = parse("user/dashboard");
        assertTrue(user.active.stream().anyMatch(text -> text.contains("common/common-dashboard::header")));
        assertTrue(user.active.stream().anyMatch(text -> text.contains("common/common-dashboard::aside")));
        Markup shared = parse("common/common-dashboard");
        assertFalse(shared.active.isEmpty());
        assertFalse(shared.active.stream().anyMatch(text -> text.contains("loginDevice")));
        assertFalse(shared.comments.stream().anyMatch(text -> text.contains("loginDevice")));
    }
}
