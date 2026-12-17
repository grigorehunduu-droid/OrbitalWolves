package winter.orbitalwolves;

/** The talking Commander. Only loaded when Simple Voice Chat is on the server (so the plugin works without it). */
interface Voice {
    /** Something happened to a Commander: summon, fight, kill, totem. It may say a line. */
    void event(NullRod.Pair p, String kind);

    /** Speak first: a warning or news for the owner (creeper behind you, build finished...). */
    default void notice(java.util.UUID owner, String kind, String line) { }

    void shutdown();
}
