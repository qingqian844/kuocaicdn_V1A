#include "kc_http1_parser.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
static void accepted(void *state,size_t n){*(uint64_t *)state+=n;}
static unsigned cases;
static void valid(const char *response,size_t length,uint64_t expected,int head){
    size_t width,offset,take;kc_http1_parser parser;uint64_t bytes;
    for(width=1;width<=length;width++){kc_http1_init(&parser,head);bytes=0;for(offset=0;offset<length;offset+=take){take=length-offset<width?length-offset:width;assert(kc_http1_feed(&parser,(const unsigned char *)response+offset,take,accepted,&bytes)==0);}assert(kc_http1_end(&parser)==0);assert(bytes==expected);assert(parser.body_bytes==expected);}cases++;
}
static void invalid(const char *response,uint64_t real_prefix){kc_http1_parser parser;uint64_t bytes=0;int parsed;kc_http1_init(&parser,0);parsed=kc_http1_feed(&parser,(const unsigned char *)response,strlen(response),accepted,&bytes);assert(parsed<0||kc_http1_end(&parser)<0);assert(bytes==real_prefix);cases++;}
int main(void){kc_http1_parser parser;uint64_t bytes=0;unsigned i;const char *header="HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n";
#define VALID(text,n,head) valid(text,sizeof(text)-1,n,head)
    VALID("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello",5,0);
    VALID("HTTP/1.0 200 OK\r\n\r\nbody",4,0);
    VALID("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nContent-Encoding: gzip\r\n\r\n\037\213\000\377",4,0);
    VALID("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3;ext=yes\r\nabc\r\n2\r\nde\r\n0\r\nTrailer: x\r\n\r\n",5,0);
    VALID("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nx",1,0);
    VALID("HTTP/1.1 204 No Content\r\n\r\n",0,0);
    VALID("HTTP/1.1 304 Not Modified\r\nContent-Length: 999\r\n\r\n",0,0);
    VALID("HTTP/1.1 200 OK\r\nContent-Length: 999\r\n\r\n",0,1);
    invalid("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nabc",3);
    invalid("HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 1\r\n\r\nx",0);
    invalid("HTTP/1.1 200 OK\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nx\r\n0\r\n\r\n",0);
    invalid("HTTP/1.1 200 OK\r\nContent-Length: 18446744073709551616\r\n\r\n",0);
    invalid("HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\n",0);
    invalid("HTTP/1.1 200 OK\nContent-Length: 1\n\nx",0);
    invalid("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nxy",1);
    invalid("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nxXX",1);
    invalid("HTTP/1.1 101 Switching Protocols\r\n\r\n",0);
    invalid("HTTP/1.1 200X\r\nContent-Length: 1\r\n\r\nx",0);
    invalid("HTTP/1.1 200 OK\r\nContent-Length : 1\r\n\r\nx",0);
    kc_http1_init(&parser,0);assert(kc_http1_feed(&parser,(const unsigned char *)header,strlen(header),accepted,&bytes)==0);
    for(i=0;i<20000;i++)assert(kc_http1_feed(&parser,(const unsigned char *)"1\r\nx\r\n",6,accepted,&bytes)==0);
    assert(kc_http1_feed(&parser,(const unsigned char *)"0\r\n\r\n",5,accepted,&bytes)==0);assert(kc_http1_end(&parser)==0);assert(bytes==20000);cases++;
    printf("portable upstream response parser: %u cases passed; positive accepted-read prefixes only; NOT nginx/Linux runtime acceptance\n",cases);return 0;
}
