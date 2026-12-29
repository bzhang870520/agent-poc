package io.agentpoc.domain;

public final class Failure extends RuntimeException {
    private final int status;
    private final String code;
    public Failure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }
    public int status() { return status; }
    public String code() { return code; }
    public static Failure bad(String message) {
        return new Failure(400, "INVALID_REQUEST", message);
    }
    public static Failure forbidden() {
        return new Failure(403, "FORBIDDEN", "Operation not permitted");
    }
    public static Failure missing() {
        return new Failure(404, "NOT_FOUND", "Resource not found");
    }
    public static Failure conflict(String message) {
        return new Failure(409, "CONFLICT", message);
    }
}
