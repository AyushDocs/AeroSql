package personal.projects.sqlite.domain;

public record UserRow(long id, String username, String email) {

    public static final int MAX_USERNAME_LENGTH = 32;
    public static final int MAX_EMAIL_LENGTH = 255;

    public UserRow {
        if (id <= 0) {
            throw new IllegalArgumentException("ID must be a positive integer: " + id);
        }
        if (username == null || username.isEmpty()) {
            throw new IllegalArgumentException("Username must not be empty");
        }
        if (username.length() > MAX_USERNAME_LENGTH) {
            throw new IllegalArgumentException(
                    "Username exceeds maximum length of " + MAX_USERNAME_LENGTH + " characters");
        }
        if (email == null || email.isEmpty()) {
            throw new IllegalArgumentException("Email must not be empty");
        }
        if (email.length() > MAX_EMAIL_LENGTH) {
            throw new IllegalArgumentException(
                    "Email exceeds maximum length of " + MAX_EMAIL_LENGTH + " characters");
        }
    }

    public static UserRow parse(String idToken, String username, String email) {
        long id;
        try {
            id = Long.parseLong(idToken);
        } catch (NumberFormatException | NullPointerException e) {
            throw new IllegalArgumentException(
                    "Invalid ID '" + idToken + "': ID must be a positive integer");
        }
        return new UserRow(id, username, email);
    }
}
