#!/usr/bin/env python3
"""Compile exactly the real producer's serializer functions independently of Nginx platform headers."""
import argparse
import hashlib
import json
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
def main():
    parser=argparse.ArgumentParser();parser.add_argument('--output',type=Path,required=True);args=parser.parse_args()
    source=(ROOT/'module/ngx_http_kc_body_io_module.c').read_text();start=source.index('static int kc_append(');end=source.index('static int kc_write_all(',start);functions=source[start:end]
    unit='#include <stdio.h>\n#include <string.h>\n#include <stddef.h>\n#define KC_LINE 16384\ntypedef struct {const char *key,*value;unsigned raw;} kc_pair;\n'+functions+r'''
int main(void) {
    kc_pair pairs[]={{"a","\b\f\n\r\t\"\\/\001\177",0},{"hash","unused",0},{"z","123",1}};
    char out[KC_LINE];size_t n;
    if(kc_json(pairs,3,out,&n,1))return 1;
    if(fwrite(out,1,n,stdout)!=n)return 2;
    return 0;
}
'''
    args.output.mkdir(parents=True,exist_ok=False);(args.output/'json-unit.c').write_text(unit,encoding='utf-8',newline='\n');(args.output/'extraction.json').write_text(json.dumps({'moduleSha256':hashlib.sha256((ROOT/'module/ngx_http_kc_body_io_module.c').read_bytes()).hexdigest(),'exactFunctionBytesSha256':hashlib.sha256(functions.encode()).hexdigest(),'scope':'actual serializer function extraction only; not full Nginx module compilation'},indent=2)+'\n')
if __name__=='__main__':main()
