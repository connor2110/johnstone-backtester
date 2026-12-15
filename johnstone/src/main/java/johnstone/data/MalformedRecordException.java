package johnstone.data;

import java.io.Serial;

/** A recorded line that is not a valid record. The reader counts it and moves on. */
public final class MalformedRecordException extends RuntimeException {
    @Serial
    private static final long serialVersionUID = 1L;

    public MalformedRecordException(String message) {
        super(message);
    }

    public MalformedRecordException(String message, Throwable cause) {
        super(message, cause);
    }
}
