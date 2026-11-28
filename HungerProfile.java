package com.legacycraft.battle;

/**
 * The eight Battle hunger/regeneration settings. Values are the table documented for Legacy Console Edition.
 * drop        = exhaustion needed to lose 1 hunger point
 * healTicks   = ticks between regeneration / starvation ticks
 * healLevel   = minimum hunger points needed to regenerate (21 = can never regenerate)
 * starveLevel = hunger points at or below which starvation damage applies (-1 = never)
 * sprintLevel = hunger points at or below which sprinting is impossible
 */
public enum HungerProfile {
    //                drop  healTicks healLvl starve sprint exHeal jump  sprJump mine   attack damage sneak walk  sprint swim  idle
    NORMAL        (4.0,  40,  4,  0, 0, 4.0, 0.2, 0.8, 0.025, 0.3, 0.1, 0.04, 0.04, 0.085, 0.03, 0.004),
    ANTI_CAMPING  (5.0,  60,  4,  0, 0, 5.0, 0.2, 0.8, 0.025, 0.3, 0.1, 0.0,  0.0,  0.05,  0.0,  0.012),
    FAST_HEALING  (4.0,  20,  8,  0, 0, 5.0, 0.2, 0.8, 0.025, 0.3, 0.1, 0.0,  0.0,  0.05,  0.0,  0.004),
    NO_STARVING   (4.0,  40,  4, -1, 0, 4.0, 0.2, 0.8, 0.025, 0.3, 0.1, 0.04, 0.04, 0.085, 0.03, 0.004),
    ALWAYS_HEALING(4.0, 100,  0, -1, 6, 4.0, 0.2, 0.8, 0.025, 0.3, 0.1, 0.04, 0.04, 0.085, 0.03, 0.004),
    NO_HUNGER     (4.0,  40, 21,  0, 0, 0.0, 0.0, 0.0, 0.0,   0.0, 0.0, 0.0,  0.0,  0.0,   0.0,  0.0),
    LEAD_FEET     (4.0,  40,  4,  0, 0, 4.0, 1.0, 2.5, 0.025, 0.3, 0.1, 0.04, 0.04, 0.2,   0.5,  0.004),
    ALWAYS_HUNGRY (1.5,  40,  4,  0, 0, 4.0, 0.2, 0.8, 0.025, 0.3, 0.1, 0.04, 0.04, 0.085, 0.03, 0.004);

    public final double drop;
    public final int healTicks;
    public final int healLevel;
    public final int starveLevel;
    public final int sprintLevel;
    public final double exHeal;
    public final double jump;
    public final double sprintJump;
    public final double mine;
    public final double attack;
    public final double damage;
    public final double sneak;
    public final double walk;
    public final double sprint;
    public final double swim;
    public final double idle;

    HungerProfile(double drop, int healTicks, int healLevel, int starveLevel, int sprintLevel, double exHeal,
                  double jump, double sprintJump, double mine, double attack, double damage,
                  double sneak, double walk, double sprint, double swim, double idle) {
        this.drop = drop;
        this.healTicks = healTicks;
        this.healLevel = healLevel;
        this.starveLevel = starveLevel;
        this.sprintLevel = sprintLevel;
        this.exHeal = exHeal;
        this.jump = jump;
        this.sprintJump = sprintJump;
        this.mine = mine;
        this.attack = attack;
        this.damage = damage;
        this.sneak = sneak;
        this.walk = walk;
        this.sprint = sprint;
        this.swim = swim;
        this.idle = idle;
    }
}
