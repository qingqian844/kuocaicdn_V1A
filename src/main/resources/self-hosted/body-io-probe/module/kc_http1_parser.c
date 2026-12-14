#include "kc_http1_parser.h"
#include <string.h>
#include <ctype.h>
#include <limits.h>
enum { STATUS=0, HEADERS=1, FIXED=2, UNTIL_EOF=3, CHUNK_SIZE=4,
       CHUNK_BODY=5, CHUNK_CR=6, CHUNK_LF=7, TRAILERS=8, DONE=9, BROKEN=10 };
static int same(const char *a,const char *b){while(*a&&*b){if(tolower((unsigned char)*a++)!=tolower((unsigned char)*b++))return 0;}return !*a&&!*b;}
static int number(const char *s,unsigned base,uint64_t *value){uint64_t n=0;unsigned d;int present=0;for(;*s;s++){if(base==16&&*s==';')break;if(*s>='0'&&*s<='9')d=(unsigned)(*s-'0');else if(base==16&&tolower((unsigned char)*s)>='a'&&tolower((unsigned char)*s)<='f')d=(unsigned)(tolower((unsigned char)*s)-'a'+10);else return -1;if(d>=base||n>(UINT64_MAX-d)/base)return -1;n=n*base+d;present=1;}if(!present)return -1;*value=n;return 0;}
void kc_http1_init(kc_http1_parser *p,int head){memset(p,0,sizeof(*p));p->head=head!=0;}
static int line(kc_http1_parser *p){char *colon,*value,*end;uint64_t n;
    if(p->stage==STATUS){
        if(p->used<12||strncmp(p->line,"HTTP/1.",7)||!(p->line[7]=='0'||p->line[7]=='1')||p->line[8]!=' '||!isdigit((unsigned char)p->line[9])||!isdigit((unsigned char)p->line[10])||!isdigit((unsigned char)p->line[11])||(p->used>12&&p->line[12]!=' '))return -1;
        p->status=(unsigned)((p->line[9]-'0')*100+(p->line[10]-'0')*10+p->line[11]-'0');p->stage=HEADERS;return 0;
    }
    if(p->stage==CHUNK_SIZE){if(number(p->line,16,&n))return -1;p->left=n;p->stage=n?CHUNK_BODY:TRAILERS;return 0;}
    if(p->stage==TRAILERS){if(!p->used){p->stage=DONE;return 0;}if(!strchr(p->line,':')||p->line[0]==' '||p->line[0]=='\t')return -1;return 0;}
    if(!p->used){
        if(p->status>=100&&p->status<200){if(p->status==101)return -1;p->stage=STATUS;p->content_length_seen=0;p->chunked=0;p->content_length=0;return 0;}
        if(p->head||p->status==204||p->status==304){p->stage=DONE;return 0;}
        if(p->chunked&&p->content_length_seen)return -1;
        if(p->chunked)p->stage=CHUNK_SIZE;else if(p->content_length_seen){p->left=p->content_length;p->stage=p->left?FIXED:DONE;}else p->stage=UNTIL_EOF;return 0;
    }
    if(p->line[0]==' '||p->line[0]=='\t'||!(colon=strchr(p->line,':')))return -1;
    {char *name;for(name=p->line;name<colon;name++)if(!isalnum((unsigned char)*name)&&!strchr("!#$%&'*+-.^_`|~",*name))return -1;if(name==p->line)return -1;}
    *colon=0;value=colon+1;while(*value==' '||*value=='\t')value++;end=value+strlen(value);while(end>value&&(end[-1]==' '||end[-1]=='\t'))*--end=0;
    if(same(p->line,"content-length")){if(p->content_length_seen||number(value,10,&n))return -1;p->content_length=n;p->content_length_seen=1;}
    if(same(p->line,"transfer-encoding")){if(p->chunked||!same(value,"chunked"))return -1;p->chunked=1;}
    return 0;
}
int kc_http1_feed(kc_http1_parser *p,const unsigned char *data,size_t n,kc_body_consumer body,void *opaque){size_t take;unsigned char c;
    while(n){
        if(p->stage==BROKEN)return -1;
        if(p->stage==DONE)goto broken; /* No pipelined/ambiguous trailing upstream response bytes. */
        if(p->stage==FIXED||p->stage==CHUNK_BODY||p->stage==UNTIL_EOF){take=n;if(p->stage!=UNTIL_EOF&&p->left<(uint64_t)take)take=(size_t)p->left;if(UINT64_MAX-p->body_bytes<take)goto broken;p->body_bytes+=take;body(opaque,take);data+=take;n-=take;if(p->stage!=UNTIL_EOF){p->left-=take;if(!p->left)p->stage=p->stage==FIXED?DONE:CHUNK_CR;}continue;}
        c=*data++;n--;
        if(p->stage==CHUNK_CR){if(c!='\r')goto broken;p->stage=CHUNK_LF;continue;}
        if(p->stage==CHUNK_LF){if(c!='\n')goto broken;p->stage=CHUNK_SIZE;continue;}
        if(((p->stage==STATUS||p->stage==HEADERS||p->stage==TRAILERS)&&++p->header_bytes>65536)||p->used+1>=sizeof(p->line)||c==0||c==127||(c<32&&c!='\r'&&c!='\n'&&c!='\t'))goto broken;
        if(c=='\n'){if(!p->used||p->line[p->used-1]!='\r')goto broken;p->line[--p->used]=0;if(line(p))goto broken;p->used=0;}
        else p->line[p->used++]=(char)c;
    }
    return 0;
broken:p->stage=BROKEN;return -1;
}
int kc_http1_end(kc_http1_parser *p){if(p->stage==UNTIL_EOF){p->stage=DONE;return 0;}return p->stage==DONE?0:-1;}
