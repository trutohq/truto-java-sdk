package one.truto.sdk;

/**
 * No response arrived (connection refused, reset, DNS, ...). Status code is 0. When the connection
 * broke after a write was sent, the write may have gone through: see {@link #isUnclearWrite()}.
 */
public class TrutoTransportException extends TrutoException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates a transport error.
     *
     * @param message the message
     * @param cause the underlying exception
     */
    public TrutoTransportException(String message, Throwable cause) {
        super(message, 0, "", null, null, cause);
    }
}
