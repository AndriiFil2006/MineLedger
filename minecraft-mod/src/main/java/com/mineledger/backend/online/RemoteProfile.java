package com.mineledger.backend.online;

import java.util.Optional;

/**
 * The signed-in person's profile exactly as the MineLedger server reports it. It carries no user ID and no
 * role: those come from {@code GET /api/v1/users/me}. It is kept in memory only and never written to a file.
 *
 * @param displayName          the name the person saved, once they have saved one
 * @param verifiedEmail        an address the sign-in service itself vouches for; never typed into the game
 * @param onboardingCompleted  the server's word on whether profile setup is done
 * @param suggestedDisplayName before setup only: the sign-in service's name for this person, to start from
 */
public record RemoteProfile(Optional<String> displayName, Optional<String> verifiedEmail, boolean onboardingCompleted,
        Optional<String> suggestedDisplayName) {
    /** What the name field starts with: the saved name, else the sign-in service's suggestion, else nothing. */
    public String startingName() { return displayName.or(() -> suggestedDisplayName).orElse(""); }

    /**
     * One plain line for the screen. The text was chosen by a person or a provider, so control characters,
     * invisible formatting characters and Minecraft formatting codes are dropped.
     */
    public static String plain(String text) {
        return text.codePoints().filter(point -> !Character.isISOControl(point) && point != '§'
                        && Character.getType(point) != Character.FORMAT)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString().strip();
    }
}
