package me.playbosswar.com.tasks;

import java.io.IOException;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Random;
import java.util.stream.Collectors;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import me.playbosswar.com.CommandTimerPlugin;
import me.playbosswar.com.enums.CommandExecutionMode;
import me.playbosswar.com.utils.CommandExecutor;
import me.playbosswar.com.utils.DatabaseUtils;
import me.playbosswar.com.utils.Files;
import me.playbosswar.com.utils.Messages;
import me.playbosswar.com.utils.ServerTime;
import me.playbosswar.com.utils.Tools;

public class TasksManager {
    private static final Random RANDOM = new Random();
    private static final String ALPHA_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private List<Task> loadedTasks = new ArrayList<>();
    private Queue<ScheduledTask> scheduledTasks = new PriorityQueue<>(Comparator.comparing(ScheduledTask::getDate));
    private Thread runnerThread;
    private Thread populateScheduleRunnerThread;
    public boolean stopRunner = false;
    public int executionsSinceLastSync = 0;
    private Clock clock = ServerTime.getClock();

    TasksManager() {
        // For testing — no plugin loading, no threads
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    public TasksManager(Plugin plugin) {
        if (plugin.getConfig().getBoolean("database.enabled")) {
            try {
                Messages.sendConsole("Loading all tasks from database");
                List<Task> tasks = DatabaseUtils.getAllTasksFromDatabase();
                loadedTasks.addAll(tasks);
                Messages.sendConsole("Loaded " + loadedTasks.size() + " tasks from database");
            } catch (SQLException e) {
                e.printStackTrace();
                throw new RuntimeException(e);
            }
        } else {
            loadedTasks.addAll(Files.deserializeJsonFilesIntoCommandTimers());
        }

        loadedTasks.forEach(task -> {
            if (task.isResetExecutionsAfterRestart()) {
                task.setTimesExecuted(0);
                task.setLastExecuted(new Date());
            }
        });

        startPopulateScheduleRunner();
        startRunner();
    }

    public Task createTask() {
        String name = "Task_" + generateRandomAlphabetic(4);
        Task task = new Task(name);
        loadedTasks.add(task);

        return task;
    }

    private static String generateRandomAlphabetic(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHA_CHARS.charAt(RANDOM.nextInt(ALPHA_CHARS.length())));
        }
        return sb.toString();
    }

    @Nullable
    public Task getTaskByName(String name) {
        Optional<Task> optionalTask = loadedTasks.stream().filter(task -> task.getName().equalsIgnoreCase(name))
                .findFirst();
        return optionalTask.orElse(null);
    }

    public void removeTask(Task task) throws IOException {
        resetScheduleForTask(task);
        if (CommandTimerPlugin.getPlugin().getConfig().getBoolean("database.enabled")) {
            try {
                CommandTimerPlugin.getTaskDao().delete(task);
                java.nio.file.Files.delete(Paths.get(Files.getTaskLocalExecutionFile(task.getId())));
                loadedTasks.remove(task);
            } catch (SQLException e) {
                e.printStackTrace();
            }
        } else {
            try {
                loadedTasks.remove(task);
                java.nio.file.Files.delete(Paths.get(Files.getTaskFile(task.getId())));
                java.nio.file.Files.delete(Paths.get(Files.getTaskLocalExecutionFile(task.getId())));
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

    }

    public List<Task> getLoadedTasks() {
        return loadedTasks;
    }

    public List<Task> getActiveTasks() {
        return loadedTasks.stream().filter(Task::isActive).collect(Collectors.toList());
    }

    public void setLoadedTasks(List<Task> loadedTasks) {
        this.loadedTasks = loadedTasks;
    }

    private void startRunner() {
        Runnable runner = new TaskRunner(this);
        Thread thread = new Thread(runner);
        thread.start();
        this.runnerThread = thread;
    }

    private void startPopulateScheduleRunner() {
        Runnable runner = new PopulateScheduleRunner(this);
        Thread thread = new Thread(runner);
        thread.start();
        this.populateScheduleRunnerThread = thread;
    }


    public void processCommandExecution(Task task, TaskCommand taskCommand) {
        if (!task.isActive()) {
            return;
        }

        CommandTimerPlugin.getScheduler().runTaskAsynchronously(() -> {
            CommandExecutor.ExecutionContext.Builder builder = new CommandExecutor.ExecutionContext.Builder()
                    .command(taskCommand.getCommand())
                    .gender(taskCommand.getGender())
                    .interval(taskCommand.getInterval())
                    .silent(taskCommand.isSilent())
                    .executionCounter(count -> executionsSinceLastSync++);

            if (task.hasCondition()) {
                builder.conditionChecker(p -> TaskValidationHelpers.processCondition(task.getCondition(), p));
            }

            boolean executed = CommandExecutor.execute(builder.build());

            if (executed) {
                task.setLastExecuted(new Date());
                task.setTimesExecuted(task.getTimesExecuted() + 1);
            }
        });
    }
    
    public Queue<ScheduledTask> getScheduledTasks() {
        return scheduledTasks;
    }

    public void resetScheduleForTask(Task task) {
        scheduledTasks.removeIf(scheduledTask -> scheduledTask.getTask().getId().equals(task.getId()));
    }


    public void populateScheduleForTask(Task task) {
        Messages.sendDebugConsole("Populating schedule for task: " + task.getName());
        if (!task.isActive()) {
            Messages.sendDebugConsole("Task " + task.getName() + " is not active, skipping scheduling");
            return;
        }

        boolean usesMinecraftTime = task.getTimes().stream().anyMatch(TaskTime::isMinecraftTime);
        if (usesMinecraftTime) {
            scheduledTasks.removeIf(st -> st.getTask().getId().equals(task.getId()));
        }

        int executionLimit = task.getExecutionLimit();
        int timesExecuted = task.getTimesExecuted();
        long totalAlreadyScheduled = scheduledTasks.stream()
                .filter(st -> st.getTask().getId().equals(task.getId())).count();

        if (executionLimit != -1) {
            int remaining = executionLimit - timesExecuted - (int) totalAlreadyScheduled;
            if (remaining <= 0) {
                Messages.sendDebugConsole(
                        "Task " + task.getName() + " has reached execution limit, skipping scheduling");
                return;
            }
        }

        ZonedDateTime now = ZonedDateTime.now(clock);

        if (!task.getTimes().isEmpty()) {
            for (TaskTime taskTime : task.getTimes()) {
                populateScheduleForTaskTime(task, taskTime, now);
            }
            return;
        }

        if (task.getIntervalStartTime() != null) {
            populateAlignedIntervalSchedule(task, now);
            return;
        }

        ZonedDateTime lastExecuted = task.getLastExecuted().toInstant().atZone(clock.getZone());
        populateIntervalOnlySchedule(task, lastExecuted, now);
    }

    private void populateScheduleForTaskTime(Task task, TaskTime taskTime, ZonedDateTime now) {
        long alreadyScheduledForThisTime = scheduledTasks.stream()
                .filter(st -> st.getTask().getId().equals(task.getId()) && st.getTaskTime() == taskTime)
                .count();

        if (alreadyScheduledForThisTime >= 50) {
            Messages.sendDebugConsole(
                    "TaskTime for task " + task.getName() + " already has 50 scheduled entries, skipping");
            return;
        }

        int maxToSchedule = 50 - (int) alreadyScheduledForThisTime;

        int executionLimit = task.getExecutionLimit();
        if (executionLimit != -1) {
            long totalAlreadyScheduled = scheduledTasks.stream()
                    .filter(st -> st.getTask().getId().equals(task.getId())).count();
            int remaining = executionLimit - task.getTimesExecuted() - (int) totalAlreadyScheduled;
            if (remaining <= 0) {
                return;
            }
            maxToSchedule = Math.min(maxToSchedule, remaining);
        }

        ZonedDateTime latestScheduledDate = scheduledTasks.stream()
                .filter(st -> st.getTask().getId().equals(task.getId()) && st.getTaskTime() == taskTime)
                .map(ScheduledTask::getDate).max(ZonedDateTime::compareTo).orElse(null);

        if (latestScheduledDate == null) {
            latestScheduledDate = now;
        } else if (latestScheduledDate.isBefore(now)) {
            latestScheduledDate = now;
        }

        if (taskTime.isRange()) {
            if (taskTime.isMinecraftTime()) {
                scheduleRangeMinecraftTime(task, taskTime, maxToSchedule, latestScheduledDate);
            } else {
                scheduleRangeRealTime(task, taskTime, maxToSchedule, latestScheduledDate);
            }
        } else {
            if (taskTime.isMinecraftTime()) {
                scheduleFixedMinecraftTime(task, taskTime, maxToSchedule, latestScheduledDate);
            } else {
                scheduleFixedRealTime(task, taskTime, maxToSchedule, latestScheduledDate);
            }
        }
    }

    private void scheduleRangeMinecraftTime(Task task, TaskTime taskTime, int maxToSchedule,
            ZonedDateTime latestScheduledDate) {
        World world = Bukkit.getWorld(taskTime.getWorld() == null ? "world" : taskTime.getWorld());
        if (world == null) {
            return;
        }

        LocalTime startRange = taskTime.getTime1();
        LocalTime endRange = taskTime.getTime2();

        LocalTime currentMcTime = Tools.getMinecraftTimeAt(world, ZonedDateTime.now(clock));
        boolean currentlyInWindow = isTimeInRange(currentMcTime, startRange, endRange);

        int mcDay = 0;
        boolean firstIteration = true;
        while (maxToSchedule > 0) {
            ZonedDateTime windowStart;
            ZonedDateTime windowEnd;

            if (firstIteration && currentlyInWindow) {
                windowStart = ZonedDateTime.now(clock);
                windowEnd = Tools.getNextMinecraftTime(world, endRange, 0);
                if (windowEnd.isBefore(windowStart)) {
                    windowEnd = Tools.getNextMinecraftTime(world, endRange, 1);
                }
            } else {
                int dayOffset = (firstIteration && currentlyInWindow) ? 1 : mcDay;
                if (firstIteration && !currentlyInWindow) {
                    dayOffset = 0;
                }
                windowStart = Tools.getNextMinecraftTime(world, startRange, dayOffset);
                windowEnd = Tools.getNextMinecraftTime(world, endRange, dayOffset);
                if (windowEnd.isBefore(windowStart)) {
                    windowEnd = Tools.getNextMinecraftTime(world, endRange, dayOffset + 1);
                }
            }
            firstIteration = false;

            if (!task.getDays().contains(windowStart.toLocalDate().getDayOfWeek())) {
                mcDay++;
                continue;
            }

            if (windowEnd.isBefore(latestScheduledDate)) {
                mcDay++;
                continue;
            }

            ZonedDateTime execTime = windowStart.isBefore(latestScheduledDate) ? latestScheduledDate : windowStart;
            long intervalSeconds = task.getInterval().toSeconds();
            if (intervalSeconds <= 0) intervalSeconds = 1;

            while (maxToSchedule > 0 && !execTime.isAfter(windowEnd)) {
                if (execTime.isAfter(latestScheduledDate)) {
                    scheduledTasks.add(new ScheduledTask(task, execTime, taskTime));
                    maxToSchedule--;
                }
                execTime = execTime.plusSeconds(intervalSeconds);
            }
            mcDay++;
        }
    }

    private void scheduleRangeRealTime(Task task, TaskTime taskTime, int maxToSchedule,
            ZonedDateTime latestScheduledDate) {
        LocalTime startRange = taskTime.getTime1();
        LocalTime endRange = taskTime.getTime2();

        int i = 0;
        while (maxToSchedule > 0) {
            ZonedDateTime date = ZonedDateTime.of(LocalDate.now(clock), startRange, clock.getZone())
                    .plusSeconds(i * task.getInterval().toSeconds());
            if (!task.getDays().contains(date.getDayOfWeek())) {
                i++;
                continue;
            }

            boolean isInRange = Tools.isTimeInRange(date.toLocalTime(), startRange, endRange);
            if (!isInRange) {
                i++;
                continue;
            }

            if (!date.isAfter(latestScheduledDate)) {
                i++;
                continue;
            }

            scheduledTasks.add(new ScheduledTask(task, date, taskTime));
            maxToSchedule--;
            i++;
        }
    }

    private void scheduleFixedMinecraftTime(Task task, TaskTime taskTime, int maxToSchedule,
            ZonedDateTime latestScheduledDate) {
        World world = Bukkit.getWorld(taskTime.getWorld() == null ? "world" : taskTime.getWorld());
        if (world == null) {
            return;
        }

        LocalTime time = taskTime.getTime1();
        int i = 0;
        int collected = 0;
        while (collected < maxToSchedule) {
            ZonedDateTime nextMinecraftTime = Tools.getNextMinecraftTime(world, time, i);
            if (task.getDays().contains(nextMinecraftTime.getDayOfWeek())
                    && nextMinecraftTime.isAfter(latestScheduledDate)) {
                scheduledTasks.add(new ScheduledTask(task, nextMinecraftTime, taskTime));
                collected++;
            }
            i++;
        }
    }

    private void scheduleFixedRealTime(Task task, TaskTime taskTime, int maxToSchedule,
            ZonedDateTime latestScheduledDate) {
        LocalTime time = taskTime.getTime1();
        int i = 0;
        int collected = 0;
        while (collected < maxToSchedule) {
            ZonedDateTime date = ZonedDateTime.of(LocalDate.now(clock), time, clock.getZone())
                    .plusDays(i);
            if (task.getDays().contains(date.getDayOfWeek())
                    && date.isAfter(latestScheduledDate)) {
                scheduledTasks.add(new ScheduledTask(task, date, taskTime));
                collected++;
            }
            i++;
        }
    }

    private void populateIntervalOnlySchedule(Task task, ZonedDateTime lastExecuted, ZonedDateTime now) {
        if (task.getInterval().toSeconds() == 0 && !task.getEvents().isEmpty()) {
            Messages.sendDebugConsole(
                    "Task " + task.getName() + "has no interval set and uses events, skipping scheduling");
            return;
        }

        long alreadyScheduled = scheduledTasks.stream()
                .filter(st -> st.getTask().getId().equals(task.getId())).count();

        if (alreadyScheduled >= 50) {
            Messages.sendDebugConsole(
                    "Task " + task.getName() + " has already been scheduled 50 times, skipping scheduling");
            return;
        }

        int maxToSchedule = 50 - (int) alreadyScheduled;

        int executionLimit = task.getExecutionLimit();
        if (executionLimit != -1) {
            int remaining = executionLimit - task.getTimesExecuted() - (int) alreadyScheduled;
            if (remaining <= 0) {
                Messages.sendDebugConsole(
                        "Task " + task.getName() + " has reached execution limit, skipping scheduling");
                return;
            }
            maxToSchedule = Math.min(maxToSchedule, remaining);
        }

        ZonedDateTime latestScheduledDate = scheduledTasks.stream()
                .filter(st -> st.getTask().getId().equals(task.getId()))
                .map(ScheduledTask::getDate).max(ZonedDateTime::compareTo).orElse(null);

        boolean hadNoScheduledTasks = (latestScheduledDate == null);
        if (latestScheduledDate == null) {
            latestScheduledDate = lastExecuted;
        }

        long intervalSeconds = task.getInterval().toSeconds();
        if (intervalSeconds <= 0) intervalSeconds = 1;

        ZonedDateTime nextExpectedExecution = lastExecuted.plusSeconds(intervalSeconds);

        if (hadNoScheduledTasks && nextExpectedExecution.isBefore(now)) {
            if (task.getDays().contains(nextExpectedExecution.toLocalDate().getDayOfWeek())) {
                scheduledTasks.add(new ScheduledTask(task, nextExpectedExecution));
                maxToSchedule--;
            }
        }

        int i = 1;
        ZonedDateTime startDate = latestScheduledDate;

        while (maxToSchedule > 0) {
            ZonedDateTime date = startDate.plusSeconds(i * intervalSeconds);
            if (!task.getDays().contains(date.getDayOfWeek())) {
                i++;
                continue;
            }

            if (date.isBefore(now)) {
                i++;
                continue;
            }

            scheduledTasks.add(new ScheduledTask(task, date));
            maxToSchedule--;
            i++;
        }
    }

    private void populateAlignedIntervalSchedule(Task task, ZonedDateTime now) {
        long alreadyScheduled = scheduledTasks.stream()
                .filter(st -> st.getTask().getId().equals(task.getId())).count();

        if (alreadyScheduled >= 50) {
            Messages.sendDebugConsole(
                    "Task " + task.getName() + " has already been scheduled 50 times, skipping scheduling");
            return;
        }

        int maxToSchedule = 50 - (int) alreadyScheduled;

        int executionLimit = task.getExecutionLimit();
        if (executionLimit != -1) {
            int remaining = executionLimit - task.getTimesExecuted() - (int) alreadyScheduled;
            if (remaining <= 0) {
                Messages.sendDebugConsole(
                        "Task " + task.getName() + " has reached execution limit, skipping scheduling");
                return;
            }
            maxToSchedule = Math.min(maxToSchedule, remaining);
        }

        ZonedDateTime latestScheduledDate = scheduledTasks.stream()
                .filter(st -> st.getTask().getId().equals(task.getId()))
                .map(ScheduledTask::getDate).max(ZonedDateTime::compareTo).orElse(null);

        long intervalSeconds = task.getInterval().toSeconds();
        if (intervalSeconds <= 0) intervalSeconds = 1;

        LocalTime startTime = task.getIntervalStartTime();
        LocalDate currentDay = now.toLocalDate();

        while (maxToSchedule > 0) {
            if (!task.getDays().contains(currentDay.getDayOfWeek())) {
                currentDay = currentDay.plusDays(1);
                continue;
            }

            ZonedDateTime anchorForDay = ZonedDateTime.of(currentDay, startTime, now.getZone());

            // Compute the first grid point at or after the effective start for this day
            ZonedDateTime effectiveStart = now;
            if (latestScheduledDate != null && latestScheduledDate.isAfter(effectiveStart)) {
                effectiveStart = latestScheduledDate;
            }

            // Use modulo to find first grid point at or after effectiveStart
            // Grid: anchor + N * interval for any integer N
            long diffSeconds = java.time.Duration.between(anchorForDay, effectiveStart).getSeconds();
            long remainder = ((diffSeconds % intervalSeconds) + intervalSeconds) % intervalSeconds;
            ZonedDateTime firstGridPoint;
            if (remainder == 0) {
                firstGridPoint = effectiveStart;
            } else {
                firstGridPoint = effectiveStart.plusSeconds(intervalSeconds - remainder);
            }

            // Only schedule points that fall on this calendar day
            ZonedDateTime endOfDay = ZonedDateTime.of(currentDay.plusDays(1), LocalTime.MIDNIGHT, now.getZone());

            ZonedDateTime gridPoint = firstGridPoint;
            while (maxToSchedule > 0 && gridPoint.isBefore(endOfDay)) {
                if (gridPoint.toLocalDate().equals(currentDay)) {
                    boolean isDuplicate = latestScheduledDate != null && !gridPoint.isAfter(latestScheduledDate);
                    if (!isDuplicate && !gridPoint.isBefore(now)) {
                        scheduledTasks.add(new ScheduledTask(task, gridPoint));
                        maxToSchedule--;
                        latestScheduledDate = gridPoint;
                    }
                }
                gridPoint = gridPoint.plusSeconds(intervalSeconds);
            }

            currentDay = currentDay.plusDays(1);
        }
    }

    public ScheduledTask getNextScheduledTask() {
        return scheduledTasks.peek();
    }


    public ScheduledTask getNextScheduledTaskForTask(Task task) {
        return scheduledTasks.stream().filter(scheduledTask -> scheduledTask.getTask().getId().equals(task.getId())).min(Comparator.comparing(ScheduledTask::getDate)).orElse(null);
    }

    public int getNextTaskCommandIndex(Task task) {
        // If it remains -1, that means that all commands should be executed
        int selectedCommandIndex = -1;
        if (task.getCommandExecutionMode().equals(CommandExecutionMode.RANDOM)) {
            selectedCommandIndex = Tools.getRandomInt(0, task.getCommands().size() - 1);
        } else if (task.getCommandExecutionMode().equals(CommandExecutionMode.ORDERED)) {
            int currentLatestCommandIndex = task.getLastExecutedCommandIndex();

            if (currentLatestCommandIndex >= task.getCommands().size() - 1) {
                selectedCommandIndex = 0;
            } else {
                selectedCommandIndex = currentLatestCommandIndex + 1;
            }
        }

        return selectedCommandIndex;
    }

    private boolean isTimeInRange(LocalTime time, LocalTime start, LocalTime end) {
        if (start.isBefore(end)) {
            return !time.isBefore(start) && !time.isAfter(end);
        } else {
            return !time.isBefore(start) || !time.isAfter(end);
        }
    }

    public void disable() {
        stopRunner = true;
        if (runnerThread != null && runnerThread.isAlive()) {
            runnerThread.interrupt();
        }
        if (populateScheduleRunnerThread != null && populateScheduleRunnerThread.isAlive()) {
            populateScheduleRunnerThread.interrupt();
        }
    }
}
