package com.readingreport.exception;

public class WeReadException extends RuntimeException {

    private final int errcode;

    public WeReadException(int errcode, String message) {
        super(message);
        this.errcode = errcode;
    }

    public int getErrcode() {
        return errcode;
    }
}
