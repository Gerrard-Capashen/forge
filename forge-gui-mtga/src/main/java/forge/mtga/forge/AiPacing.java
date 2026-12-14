package forge.mtga.forge;

/** Host-selected presentation time for a private Commander game. */
public enum AiPacing {
    Instant(0), Fast(500), Normal(1500), Relaxed(3000);

    private final int milliseconds;

    AiPacing(int milliseconds) { this.milliseconds = milliseconds; }

    int duration(AiActionPacer.Action action) {
        return switch (action) {
            case LAND -> Math.min(milliseconds / 3, 700);
            case RESOLUTION -> milliseconds / 2;
            case STACK, ATTACK, BLOCK -> milliseconds;
        };
    }

    public static AiPacing preference(String saved) {
        if (saved != null) {
            for (AiPacing choice : values()) if (choice.name().equals(saved)) return choice;
        }
        return Normal;
    }
}
