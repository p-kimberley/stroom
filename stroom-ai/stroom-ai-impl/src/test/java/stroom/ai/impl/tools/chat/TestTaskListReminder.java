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

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TestTaskListReminder {

    private static final String UNFINISHED = """
            {"tasks": [{"title": "Survey", "status": "completed"}, {"title": "Translate", "status": "in_progress"}]}""";
    private static final String FINISHED = """
            {"tasks": [{"title": "Survey", "status": "completed"}, {"title": "Translate", "status": "completed"}]}""";

    @Test
    void aListLeftUnchangedIsRemindedAboutEveryFewSteps() {
        final TaskListReminder reminder = new TaskListReminder();
        assertThat(reminder.afterStep(List.of(call(ToolName.TASK_LIST.id(), UNFINISHED)))).isFalse();

        assertThat(steps(reminder, TaskListReminder.STEPS_BEFORE_REMINDER - 1)).isFalse();
        assertThat(reminder.afterStep(List.of(call("read_stream", "{}")))).isTrue();
        // Then not again straight away.
        assertThat(steps(reminder, TaskListReminder.STEPS_BEFORE_REMINDER - 1)).isFalse();
        assertThat(reminder.afterStep(List.of(call("read_stream", "{}")))).isTrue();
    }

    @Test
    void anUpdateStartsTheCountAgain() {
        final TaskListReminder reminder = new TaskListReminder();
        reminder.afterStep(List.of(call(ToolName.TASK_LIST.id(), UNFINISHED)));
        steps(reminder, TaskListReminder.STEPS_BEFORE_REMINDER - 1);

        // Updated alongside another call.
        assertThat(reminder.afterStep(List.of(call("read_stream", "{}"), call(ToolName.TASK_LIST.id(), UNFINISHED))))
                .isFalse();
        assertThat(steps(reminder, TaskListReminder.STEPS_BEFORE_REMINDER - 1)).isFalse();
    }

    @Test
    void thereIsNoReminderWithoutAListOrOnceItIsDone() {
        final TaskListReminder noList = new TaskListReminder();
        assertThat(steps(noList, TaskListReminder.STEPS_BEFORE_REMINDER * 2)).isFalse();

        final TaskListReminder done = new TaskListReminder();
        done.afterStep(List.of(call(ToolName.TASK_LIST.id(), UNFINISHED)));
        done.afterStep(List.of(call(ToolName.TASK_LIST.id(), FINISHED)));
        assertThat(steps(done, TaskListReminder.STEPS_BEFORE_REMINDER * 2)).isFalse();
    }

    @Test
    void aRunCarryingOnAfterAnApprovalRemindsAboutTheListItKept() {
        // The run stopped for the user's approval just after writing its list, and carries on once they give it:
        // otherwise a list can go unchanged for the 59 tool calls after it.
        final TaskListReminder carryingOn = TaskListReminder.continuing(UNFINISHED);

        assertThat(steps(carryingOn, TaskListReminder.STEPS_BEFORE_REMINDER - 1)).isFalse();
        assertThat(carryingOn.afterStep(List.of(call("read_stream", "{}")))).isTrue();

        // Nothing to remind about without a list, once it is done, or if it can't be read.
        assertThat(steps(TaskListReminder.continuing(null), TaskListReminder.STEPS_BEFORE_REMINDER * 2)).isFalse();
        assertThat(steps(TaskListReminder.continuing(FINISHED), TaskListReminder.STEPS_BEFORE_REMINDER * 2))
                .isFalse();
        assertThat(steps(TaskListReminder.continuing("not json"), TaskListReminder.STEPS_BEFORE_REMINDER * 2))
                .isFalse();
    }

    @Test
    void aFailedUpdateLeavesTheListAsItWas() {
        final TaskListReminder reminder = new TaskListReminder();
        reminder.afterStep(List.of(call(ToolName.TASK_LIST.id(), UNFINISHED)));
        reminder.afterStep(List.of(call(ToolName.TASK_LIST.id(), "not json")));

        assertThat(steps(reminder, TaskListReminder.STEPS_BEFORE_REMINDER)).isTrue();
    }

    @Test
    void theReminderQuotesTheBuildsProgressOnOneLine() {
        assertThat(TaskListReminder.reminder(null)).isEqualTo(TaskListReminder.REMINDER);
        assertThat(TaskListReminder.reminder("  ")).isEqualTo(TaskListReminder.REMINDER);
        assertThat(TaskListReminder.reminder("step 15 of 17, indexed; done: surveyed, catalogue"))
                .isEqualTo("Reminder: your task list hasn't changed for a few steps. The build's latest progress: "
                           + "step 15 of 17, indexed; done: surveyed, catalogue. If you have finished a step or "
                           + "started another, update it with task_list now, so the user can follow along.");
        // A progress line from another server, however it is written, can't make the reminder longer or two lines.
        assertThat(TaskListReminder.reminder("step 2 of 3,\n validated")).contains("step 2 of 3, validated.")
                .doesNotContain("\n");
        final String cut = TaskListReminder.reminder("x".repeat(TaskListReminder.MAX_PROGRESS * 2));
        assertThat(cut).contains("x".repeat(TaskListReminder.MAX_PROGRESS) + "….")
                .doesNotContain("x".repeat(TaskListReminder.MAX_PROGRESS + 1));
    }

    @Test
    void aSavedResultLeavesOutTheReminderAddedToIt() {
        assertThat(TaskListReminder.withoutReminder("42 errors\n\n" + TaskListReminder.REMINDER))
                .isEqualTo("42 errors");
        assertThat(TaskListReminder.withoutReminder("{\"a\": 1}\n\n" + TaskListReminder.reminder(
                "step 3 of 5, validated; done: surveyed"))).isEqualTo("{\"a\": 1}");
        assertThat(TaskListReminder.withoutReminder("42 errors")).isEqualTo("42 errors");
        assertThat(TaskListReminder.withoutReminder(null)).isNull();
        // A result that only quotes the reminder (a file read back) keeps it: it isn't the result's last line.
        final String quoting = "line 1\n\n" + TaskListReminder.REMINDER + "\nline 3";
        assertThat(TaskListReminder.withoutReminder(quoting)).isEqualTo(quoting);
    }

    // Takes steps without updating the list, and returns true if any of them gave a reminder.
    private static boolean steps(final TaskListReminder reminder, final int count) {
        boolean reminded = false;
        for (int i = 0; i < count; i++) {
            reminded |= reminder.afterStep(List.of(call("read_stream", "{}")));
        }
        return reminded;
    }

    private static ToolExecutionRequest call(final String name, final String arguments) {
        return ToolExecutionRequest.builder().id(name).name(name).arguments(arguments).build();
    }
}
