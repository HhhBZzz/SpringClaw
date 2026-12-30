package com.springclaw.service.ai;

/** 模型调用在 IO 层失败:信息里带上了 cause 链上第一个有文案的 cause 的类型与文案(调用方只读 getMessage()),原错误挂在 cause 上。 */
public final class ModelCallException extends RuntimeException {

    public ModelCallException(String message, Throwable cause) {
        super(message, cause);
    }
}
