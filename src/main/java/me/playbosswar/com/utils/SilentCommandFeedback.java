package me.playbosswar.com.utils;

import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

public final class SilentCommandFeedback {
    private static final String[] RULE_NAMES = { "sendCommandFeedback", "send_command_feedback" };

    private SilentCommandFeedback() {
    }

    public static void run(boolean silent, Runnable action) {
        if (!silent) {
            action.run();
            return;
        }

        run(Bukkit.getWorlds(), action);
    }

    static void run(Collection<World> worlds, Runnable action) {
        Map<World, String> previousValues = new LinkedHashMap<>();
        Map<World, String> ruleNames = new LinkedHashMap<>();

        for (World world : worlds) {
            String ruleName = findRuleName(world);
            if (ruleName == null) {
                continue;
            }

            previousValues.put(world, world.getGameRuleValue(ruleName));
            ruleNames.put(world, ruleName);
            world.setGameRuleValue(ruleName, "false");
        }

        try {
            action.run();
        } finally {
            previousValues.forEach((world, value) -> world.setGameRuleValue(ruleNames.get(world), value));
        }
    }

    private static String findRuleName(World world) {
        for (String ruleName : RULE_NAMES) {
            if (world.isGameRule(ruleName)) {
                return ruleName;
            }
        }

        return null;
    }
}
