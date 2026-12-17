package winter.orbitalwolves;

/** The talking Commander. Only loaded when Simple Voice Chat is on the server (so the plugin works without it). */
interface Voice {
    /** Something happened to a Commander: summon, fight, kill, totem. It may say a line. */
    void event(NullRod.Pair p, String kind);

    void shutdown();
}
