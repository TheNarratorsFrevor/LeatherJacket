package me.cortex.nvidium.iris;

/** CONTRACT (frozen). Thrown when the active shaderpack cannot be rendered by Nvidium; the pack gets blacklisted. */
public class UnsupportedPackException extends RuntimeException {
    public UnsupportedPackException(String reason) { super(reason); }
    public UnsupportedPackException(String reason, Throwable cause) { super(reason, cause); }
}
