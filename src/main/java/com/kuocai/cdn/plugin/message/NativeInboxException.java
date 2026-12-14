package com.kuocai.cdn.plugin.message;

/** Safe finite bridge error. Never includes SQL, message contents, cursor keys or credentials. */
public final class NativeInboxException extends IllegalArgumentException {
    private final String code;private final int status;
    public NativeInboxException(String code,String message,int status){super(message);this.code=code;this.status=status;}
    public String getCode(){return code;}
    public int getStatus(){return status;}
}
