package com.todtnwater.studynote.importer;

/** 가져오기를 중단해야 하는 오류. 메시지는 사용자에게 그대로 보여 줌 (한국어). */
public class NotionImportException extends RuntimeException {

    public NotionImportException(String message) {
        super(message);
    }

    public NotionImportException(String message, Throwable cause) {
        super(message, cause);
    }
}
