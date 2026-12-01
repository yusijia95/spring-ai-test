package com.yusijia.houseclientservices.agent.rag.parse;

/**
 * 文档解析失败。
 * <p>
 * 为什么要单独的异常类型而不是 {@code IllegalArgumentException}：上传接口要把
 * "用户传了个坏文件"（400）和"服务器自己出错"（500）分开。
 * {@code userMessage} 是可以直接回给客户端的文案，不含堆栈与路径。
 */
public class DocumentParseException extends RuntimeException {

    private final String userMessage;

    public DocumentParseException(String userMessage) {
        super(userMessage);
        this.userMessage = userMessage;
    }

    public DocumentParseException(String userMessage, Throwable cause) {
        super(userMessage, cause);
        this.userMessage = userMessage;
    }

    public String userMessage() {
        return userMessage;
    }
}
