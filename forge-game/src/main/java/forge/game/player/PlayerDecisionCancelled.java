package forge.game.player;

/** A blocked decision lost its player. Intermediate operations must let this reach their recovery boundary. */
public final class PlayerDecisionCancelled extends RuntimeException {
    private final Player player;

    public PlayerDecisionCancelled(Player player) {
        super("Decision maker left the game", null, false, false);
        this.player = player;
    }

    public Player player() { return player; }
}
