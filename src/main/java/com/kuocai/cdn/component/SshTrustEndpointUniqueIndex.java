package com.kuocai.cdn.component;
import java.util.*;

/** Metadata contract only. Database names do not establish remote-host identity. */
final class SshTrustEndpointUniqueIndex {
 static final class Part {
  final String name,column,type; final int seq,nonUnique; final Long prefix;
  Part(String name,int seq,int nonUnique,String column,Long prefix,String type){this.name=name;this.seq=seq;this.nonUnique=nonUnique;this.column=column;this.prefix=prefix;this.type=type;}
 }
 static void require(List<Part> rows){
  if(rows==null)throw new IllegalStateException("schema unavailable");
  Map<String,List<Part>> groups=new HashMap<>();
  for(Part p:rows){
   if(p==null||p.name==null||p.name.isEmpty()||p.seq<1||(p.nonUnique!=0&&p.nonUnique!=1))throw new IllegalStateException("schema unavailable");
   groups.computeIfAbsent(p.name,k->new ArrayList<>()).add(p);
  }
  for(List<Part> index:groups.values()){
   if(index.size()!=2)continue;
   index.sort(Comparator.comparingInt(p->p.seq));Part a=index.get(0),b=index.get(1);
   if(a.seq!=1||b.seq!=2||a.nonUnique!=0||b.nonUnique!=0||a.prefix!=null||b.prefix!=null||
      !"BTREE".equalsIgnoreCase(a.type)||!"BTREE".equalsIgnoreCase(b.type))continue;
   if(("host".equals(a.column)&&"ssh_port".equals(b.column))||("ssh_port".equals(a.column)&&"host".equals(b.column)))return;
  }
  throw new IllegalStateException("schema unavailable");
 }
}
