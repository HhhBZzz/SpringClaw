package com.springclaw.service.ai;

/** 模型的流式输出在收到结束原因(finish_reason)之前就断开了:已经发出去的片不收回,流以这个错误结束。 */
public final class ModelStreamTruncatedException extends RuntimeException {

    public static final String MESSAGE = "模型输出在收到结束标记前被中断: premature end of stream before finish_reason";

    public ModelStreamTruncatedException() {
        super(MESSAGE);
    }
}
