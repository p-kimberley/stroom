/*
 * Copyright 2026 Crown Copyright
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package stroom.ai.impl.tools.chat;

import stroom.ai.impl.tools.ToolName;
import stroom.util.shared.NullSafe;

import dev.langchain4j.agent.tool.ToolExecutionRequest;

import java.util.List;
import java.util.Map;

/// Reminds the model to keep its task list up to date. Models often write the list when they start and then forget
/// it, so the user sees the first step in progress throughout. Once the model has kept a list with steps still to
/// do, it is reminded after every few steps in which it hasn't updated it. One is made each time a run works on a
/// question, from the question's list so far (see [#continuing(String)]), as a run that stops for the user's
/// approval carries on afresh once they give it.
public final class TaskListReminder {

    /// How many steps without an update before the model is reminded.
    static final int STEPS_BEFORE_REMINDER = 5;

    // How the reminder starts, by which it is found again in a result it was added to.
    private static final String REMINDER_START = "Reminder: your task list hasn't changed for a few steps.";
    private static final String REMINDER_END = " If you have finished a step or started another, update it with "
                                               + ToolName.TASK_LIST.id() + " now, so the user can follow along.";
    /// The longest build progress line quoted, in characters.
    static final int MAX_PROGRESS = 500;

    /// What the model is told when no build progress is known.
    public static final String REMINDER = REMINDER_START + REMINDER_END;

    private boolean unfinished;
    private int stepsSinceUpdate;

    /// @param taskListJson The question's latest task list, as [TaskListTool] stores it, or null if it has none.
    /// @return A reminder carrying on from it: one that reminds about a list with steps still to do, as one would
    /// that had seen it written.
    public static TaskListReminder continuing(final String taskListJson) {
        final TaskListReminder reminder = new TaskListReminder();
        if (taskListJson != null) {
            try {
                reminder.unfinished = hasUnfinished(TaskListTool.tasks(taskListJson));
            } catch (final IllegalArgumentException e) {
                // Not a list it can read, so nothing to remind about.
            }
        }
        return reminder;
    }

    /// Notes the tool calls the model made in a step.
    ///
    /// @param requests The step's tool calls.
    /// @return True if the model is to be reminded about its task list after this step.
    public boolean afterStep(final List<ToolExecutionRequest> requests) {
        final ToolExecutionRequest update = requests.stream()
                .filter(request -> ToolName.TASK_LIST.id().equals(request.name()))
                .reduce((first, second) -> second)
                .orElse(null);
        if (update != null) {
            try {
                unfinished = hasUnfinished(TaskListTool.tasks(update.arguments()));
            } catch (final IllegalArgumentException e) {
                // The call failed, so the list is as it was.
            }
            stepsSinceUpdate = 0;
            return false;
        }
        if (!unfinished) {
            return false;
        }
        stepsSinceUpdate++;
        if (stepsSinceUpdate >= STEPS_BEFORE_REMINDER) {
            stepsSinceUpdate = 0;
            return true;
        }
        return false;
    }

    /// What the model is told, with the build's latest progress where a build tool has given it, so the reminder
    /// says what has been done rather than leaving the model to work it out.
    ///
    /// @param buildProgress The latest `next.progress` a build tool's result gave in this run (e.g. `step 15 of 17,
    ///                      indexed; done: surveyed, ...`), or null for none.
    /// @return The reminder.
    public static String reminder(final String buildProgress) {
        if (NullSafe.isBlankString(buildProgress)) {
            return REMINDER;
        }
        // On one line, as the reminder is found again as a result's last line (see withoutReminder).
        String progress = buildProgress.strip().replaceAll("\\s+", " ");
        if (progress.length() > MAX_PROGRESS) {
            progress = progress.substring(0, MAX_PROGRESS) + "…";
        }
        return REMINDER_START + " The build's latest progress: " + progress + "." + REMINDER_END;
    }

    /// A tool result's text without the reminder added to it, as it is saved to a workspace file: otherwise reading
    /// the file back shows the reminder as if the tool had said it.
    ///
    /// @param text A tool result's text, as the model was given it, or null.
    /// @return The text without a reminder at its end.
    public static String withoutReminder(final String text) {
        if (text == null) {
            return null;
        }
        final int at = text.lastIndexOf("\n\n" + REMINDER_START);
        return at < 0 || text.indexOf('\n', at + 2) >= 0
                ? text
                : text.substring(0, at);
    }

    /// @param tasks A task list as [TaskListTool] stores it.
    /// @return True if any of its steps isn't completed.
    static boolean hasUnfinished(final List<Map<String, String>> tasks) {
        return tasks.stream().anyMatch(task -> !TaskListTool.COMPLETED.equals(task.get(TaskListTool.STATUS)));
    }
}
