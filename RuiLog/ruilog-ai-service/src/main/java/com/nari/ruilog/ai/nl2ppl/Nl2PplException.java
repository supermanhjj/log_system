package com.nari.ruilog.ai.nl2ppl;

/** NL→PPL 的带阶段失败：前端按 stage 如实展示，不把"没配模型"说成"检索失败"。 */
public class Nl2PplException extends RuntimeException {

    private final String stage;
    private final String detail;
    private final String hint;

    public Nl2PplException(String stage, String message, String detail, String hint) {
        super(message);
        this.stage = stage;
        this.detail = detail == null ? "" : detail;
        this.hint = hint == null ? "" : hint;
    }

    public String stage() {
        return stage;
    }

    public String detail() {
        return detail;
    }

    public String hint() {
        return hint;
    }
}
