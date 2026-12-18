/*
 * Copyright (c) 2026 Nomikosi Consulting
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

package com.converter;

import com.converter.core.TextEncoder;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

class ConverterBatchTest {
    private final List<String> written = new ArrayList<>();
    private final List<ConverterBatch.Note> warnings = new ArrayList<>();
    private final List<ConverterBatch.Note> failed = new ArrayList<>();

    private static ConverterBatch.Result file(String name) {
        return new ConverterBatch.Result(null, name, "value");
    }

    @Test void cancellingDuringLastRenderOrWhileQueuedPreventsWrites() {
        var queue = new ArrayList<Runnable>();
        var cancelled = new AtomicBoolean(true);
        Runnable write = () -> fail("cancelled batch wrote files");
        ConverterBatch.scheduleWrite(cancelled::get, queue::add, write);
        assertThat(queue).isEmpty();
        cancelled.set(false);
        ConverterBatch.scheduleWrite(cancelled::get, queue::add, write);
        cancelled.set(true);
        assertThat(queue).hasSize(1);
        queue.removeFirst().run();
    }

    @Test void failedFilesDoNotPreventLaterWritesAndFallbackIsReported() {
        var files = List.of(file("a.csv"), file("b.csv"), file("c.csv"), file("d.csv"));
        ConverterBatch.scheduleWrite(() -> false, Runnable::run, () ->
              ConverterBatch.writeAll(files, () -> false, result -> {
                  if (result.outputName().equals("a.csv")) throw new IOException("read only");
                  if (result.outputName().equals("b.csv")) throw new IllegalStateException("moved");
                  return TextEncoder.forSave(result == files.get(2) ? "\u20ac" : "abc", "CSV",
                        new byte[0], StandardCharsets.US_ASCII, "\n");
              }, written, warnings, failed));
        assertThat(written).containsExactly("c.csv", "d.csv");
        assertThat(failed).extracting(ConverterBatch.Note::name).containsExactly("a.csv", "b.csv");
        assertThat(warnings).singleElement().satisfies(note -> {
            assertThat(note.name()).isEqualTo("c.csv");
            assertThat(note.reason()).contains("UTF-8", "US-ASCII");
        });
    }

    @Test void cancellingBetweenWritesStopsBeforeTheNextFile() {
        var cancelled = new AtomicBoolean();
        ConverterBatch.writeAll(List.of(file("a"), file("b")), cancelled::get, result -> {
            cancelled.set(true);
            return TextEncoder.forSave(result.text(), "CSV", null, null, "\n");
        }, written, warnings, failed);
        assertThat(written).containsExactly("a");
        assertThat(failed).isEmpty();
    }

    @Test void cancellationIsNeverReportedAsAnIndividualWriteFailure() {
        assertThatThrownBy(() -> ConverterBatch.writeAll(List.of(file("a")), () -> false,
              result -> { throw new CancellationException(); }, written, warnings, failed))
              .isInstanceOf(CancellationException.class);
        assertThat(failed).isEmpty();
    }
}
