package me.playbosswar.com.utils;

import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SilentCommandFeedbackTest {

    private static World worldWithRule(String ruleName, String initialValue) {
        Map<String, String> rules = new HashMap<>();
        rules.put(ruleName, initialValue);
        World world = mock(World.class);
        when(world.isGameRule(anyString())).thenAnswer(inv -> rules.containsKey(inv.<String>getArgument(0)));
        when(world.getGameRuleValue(anyString())).thenAnswer(inv -> rules.get(inv.<String>getArgument(0)));
        when(world.setGameRuleValue(anyString(), anyString())).thenAnswer(inv -> {
            rules.put(inv.getArgument(0), inv.getArgument(1));
            return true;
        });
        return world;
    }

    @Test
    void run_disablesFeedbackOnEveryWorldDuringActionAndRestoresAfter() {
        World overworld = worldWithRule("sendCommandFeedback", "true");
        World nether = worldWithRule("sendCommandFeedback", "true");

        SilentCommandFeedback.run(Arrays.asList(overworld, nether), () -> {
            assertEquals("false", overworld.getGameRuleValue("sendCommandFeedback"));
            assertEquals("false", nether.getGameRuleValue("sendCommandFeedback"));
        });

        assertEquals("true", overworld.getGameRuleValue("sendCommandFeedback"));
        assertEquals("true", nether.getGameRuleValue("sendCommandFeedback"));
    }

    @Test
    void run_keepsFeedbackDisabledWhenItWasAlreadyOff() {
        World world = worldWithRule("sendCommandFeedback", "false");

        SilentCommandFeedback.run(Collections.singletonList(world), () -> {
        });

        assertEquals("false", world.getGameRuleValue("sendCommandFeedback"));
    }

    @Test
    void run_usesSnakeCaseRuleNameOnNewerVersions() {
        World world = worldWithRule("send_command_feedback", "true");

        SilentCommandFeedback.run(Collections.singletonList(world),
                () -> assertEquals("false", world.getGameRuleValue("send_command_feedback")));

        assertEquals("true", world.getGameRuleValue("send_command_feedback"));
    }

    @Test
    void run_restoresFeedbackWhenActionThrows() {
        World world = worldWithRule("sendCommandFeedback", "true");

        assertThrows(IllegalStateException.class, () -> SilentCommandFeedback.run(Collections.singletonList(world),
                () -> {
                    throw new IllegalStateException("boom");
                }));

        assertEquals("true", world.getGameRuleValue("sendCommandFeedback"));
    }

    @Test
    void run_withSilentFalseRunsActionWithoutTouchingGamerules() {
        boolean[] ran = new boolean[1];

        SilentCommandFeedback.run(false, () -> ran[0] = true);

        assertTrue(ran[0]);
    }

    @Test
    void run_skipsWorldsWithoutTheRule() {
        World world = mock(World.class);

        SilentCommandFeedback.run(Collections.singletonList(world), () -> {
        });

        verify(world, never()).setGameRuleValue(anyString(), anyString());
    }
}
