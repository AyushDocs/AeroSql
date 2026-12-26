package personal.projects.sqlite.exceptions;

/** Thrown when a valid SQLite feature is recognized but not supported by AeroSQL. */
public class UnsupportedFeatureException extends RuntimeException {
    public UnsupportedFeatureException(String message) {
        super(message);
    }
}
