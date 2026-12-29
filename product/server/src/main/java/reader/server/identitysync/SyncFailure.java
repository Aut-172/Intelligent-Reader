package reader.server.identitysync;

import org.springframework.http.HttpStatus;

public final class SyncFailure extends RuntimeException {
    private final String code;
    private final HttpStatus status;

    public SyncFailure(String code, HttpStatus status) {
        super(code);
        this.code = code;
        this.status = status;
    }

    public String code() { return code; }
    public HttpStatus status() { return status; }
}
