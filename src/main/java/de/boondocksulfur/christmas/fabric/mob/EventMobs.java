package de.boondocksulfur.christmas.fabric.mob;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.golem.SnowGolem;

/** Scoreboard tags of the event mobs; they survive restarts with the entity. */
public final class EventMobs {

    public static final String TAG_WICHTEL = "XMAS_WICHTEL";
    public static final String TAG_ELF = "XMAS_ELF";
    public static final String TAG_SNOWMAN = "XMAS_SNOWMAN";

    private EventMobs() {
    }

    public static boolean isWichtel(Entity entity) {
        return entity.entityTags().contains(TAG_WICHTEL);
    }

    public static boolean isElf(Entity entity) {
        return entity.entityTags().contains(TAG_ELF);
    }

    public static boolean isSnowman(Entity entity) {
        return entity instanceof SnowGolem && entity.entityTags().contains(TAG_SNOWMAN);
    }

    /** Wichtel or elf. */
    public static boolean isHelperMob(Entity entity) {
        return isWichtel(entity) || isElf(entity);
    }

    public static boolean isEventMob(Entity entity) {
        return isHelperMob(entity) || isSnowman(entity);
    }
}
