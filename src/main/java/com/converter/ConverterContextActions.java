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

import com.converter.core.ConversionOptions;
import com.converter.core.ConversionPipeline;
import com.converter.core.FormatDetector;
import com.converter.core.Formats;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;

/**
 * Actions that reach the converter from the rest of the IDE — an open editor or
 * a file in the Project view — instead of requiring text to be pasted into the
 * tool window.
 */
public final class ConverterContextActions {

    private ConverterContextActions() {}

    /** Text size above which conversion runs on a background task with a progress bar. */
    private static final int BACKGROUND_THRESHOLD_CHARS = 100_000;

    // ── Shared context extraction ────────────────────────────────────────

    /**
     * What an action should operate on. Either {@code text} is already in hand
     * (an editor selection or document, both in memory) or {@code file} has to be
     * read — which is deliberately deferred, because reading a file on the EDT is
     * exactly what freezes the IDE on a large one.
     */
    record Source(String text, VirtualFile file, String name) {

        /** Size in characters if known without reading, else the file's byte length. */
        long approximateSize() {
            return text != null ? text.length() : file.getLength();
        }

        /**
         * Resolves the text. Must not be called on the EDT when backed by a file.
         *
         * <p>An unsaved editor Document wins over the bytes on disk: autosave is
         * off by default and does not fire when focus moves to the Project view,
         * so reading the file directly produced a silently stale conversion with
         * an unbounded staleness window. The file itself is decoded as the tool
         * window's Open decodes it, preferring the charset the IDE has for it.
         *
         * <p>Only the document is read under a read action. Held across the
         * disk read as well, it kept every edit in the IDE waiting until a large
         * file on a slow drive was in.
         */
        String resolve() throws java.io.IOException {
            if (text != null) return text;
            if (Formats.FMT_PROTO_PAYLOAD.equals(Formats.inputForFileName(file.getName())))
                return java.util.HexFormat.of().formatHex(file.contentsToByteArray());
            // runReadAction(Computable), not ReadAction.compute(ThrowableComputable):
            // the latter is deprecated as of 2026.2 and the verifier flags it.
            String open = ApplicationManager.getApplication().runReadAction(
                  (com.intellij.openapi.util.Computable<String>) () -> {
                      var document = com.intellij.openapi.fileEditor.FileDocumentManager
                            .getInstance().getCachedDocument(file);
                      return document == null ? null : document.getText();
                  });
            if (open != null) return open;
            return com.converter.core.TextDecoder.decode(file.contentsToByteArray(), file.getCharset()).text();
        }
    }

    /**
     * Editor selection first, then the whole editor document, then the selected
     * file. Runs on the EDT, so it only ever touches in-memory state.
     */
    private static Source sourceFrom(AnActionEvent e) {
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        VirtualFile file = e.getData(CommonDataKeys.VIRTUAL_FILE);
        String name = file == null ? null : file.getName();

        if (file != null && Formats.FMT_PROTO_PAYLOAD.equals(Formats.inputForFileName(name)))
            return new Source(null, file, name);
        if (editor != null) {
            String selected = editor.getSelectionModel().getSelectedText();
            if (selected != null && !selected.isBlank()) return new Source(selected, null, name);
            String all = editor.getDocument().getText();
            if (!all.isBlank()) return new Source(all, null, name);
        }

        if (file != null && !file.isDirectory() && file.isValid()) {
            return new Source(null, file, name);
        }
        return null;
    }

    /**
     * True when the context is something the plugin can actually read; see
     * {@link ContextDecisions#offer}. Only the first
     * {@link ContextDecisions#MENU_SNIFF_CHARS} characters are looked at, of a
     * selection as much as of a document: the whole selection was copied and
     * sniffed every time a menu opened.
     */
    private static boolean isConvertible(AnActionEvent e) {
        VirtualFile file = e.getData(CommonDataKeys.VIRTUAL_FILE);
        if (file != null && file.isDirectory()) file = null;
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        if (editor == null && file == null) return false;
        ContextDecisions.Kind kind = file == null ? ContextDecisions.Kind.PLAIN
              : ContextDecisions.kindOf(file.getFileType().getName(),
                    file.getFileType() instanceof com.intellij.openapi.fileTypes.PlainTextFileType
                          || file.getFileType() instanceof com.intellij.openapi.fileTypes.UnknownFileType);
        CharSequence selection = null, prefix = null;
        if (editor != null) {
            CharSequence text = editor.getDocument().getImmutableCharSequence();
            var selectionModel = editor.getSelectionModel();
            if (selectionModel.hasSelection()) {
                int start = selectionModel.getSelectionStart();
                selection = text.subSequence(start,
                      Math.min(selectionModel.getSelectionEnd(), start + ContextDecisions.MENU_SNIFF_CHARS));
            }
            prefix = text.subSequence(0, Math.min(text.length(), ContextDecisions.MENU_SNIFF_CHARS));
        } else if (kind != ContextDecisions.Kind.DATA && Formats.inputForFileName(file.getName()) == null) {
            return false;     // a file in the Project view: its name or type has to say
        }
        return ContextDecisions.offer(file == null ? null : file.getName(), kind, selection, prefix);
    }

    /**
     * The files of a Project view selection of more than one, which convert as
     * a batch; null for one file or for an editor, which convert as before.
     * Directories in the selection are passed over, not walked.
     */
    static java.util.List<VirtualFile> selectedFiles(AnActionEvent e) {
        if (e.getData(CommonDataKeys.EDITOR) != null) return null;
        VirtualFile[] selection = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
        if (selection == null || selection.length < 2) return null;
        java.util.List<VirtualFile> files = new java.util.ArrayList<>();
        for (VirtualFile file : selection) if (file.isValid() && !file.isDirectory()) files.add(file);
        return files;
    }

    /** Whether a batch holds a file the converter reads, by its name or the IDE's type for it. */
    private static boolean anyConvertible(java.util.List<VirtualFile> files) {
        for (VirtualFile file : files) {
            if (Formats.inputForFileName(file.getName()) != null) return true;
            if (ContextDecisions.kindOf(file.getFileType().getName(), false) == ContextDecisions.Kind.DATA) return true;
        }
        return false;
    }

    private static String formatFor(String fileName, String text) {
        return ContextDecisions.formatFor(fileName, text);
    }

    private static void notifyError(Project project, String message) {
        ConverterNotifications.error(project, "Be Water: conversion failed", message);
    }

    // ── Open in the tool window ──────────────────────────────────────────

    /**
     * Loads the current editor selection, editor contents, or selected file into
     * the converter panel and focuses the tool window.
     */
    public static class SendToConverter extends AnAction implements DumbAware {

        @Override public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.BGT;
        }

        @Override public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabledAndVisible(e.getProject() != null && isConvertible(e));
        }

        @Override public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            Source source = sourceFrom(e);
            if (project == null || source == null) return;
            // The same question the toolbar's Open asks: the panel's editor is
            // what slows down on a large document, whichever way it arrives.
            if (source.approximateSize() > ConverterFileOps.LARGE_FILE_WARNING_BYTES
                  && !ConverterDialogs.confirm(project, null, "Large File",
                        String.format("%s is %,d MB. Loading large files may be slow. Continue?",
                              describe(source), source.approximateSize() / (1024 * 1024))))
                return;
            withResolvedText(project, source, "Loading " + describe(source), text ->
                  ConverterToolWindowAccess.withPanel(project,
                        panel -> panel.loadContent(text, formatFor(source.name(), text))));
        }
    }

    private static String describe(Source source) {
        return source.name() == null ? "selection" : source.name();
    }

    /**
     * Hands {@code onText} the source's text on the EDT, reading the file on a
     * background task first when the source is a file large enough that reading
     * it inline could stall the UI.
     */
    private static void withResolvedText(Project project, Source source, String title,
          java.util.function.Consumer<String> onText) {
        if (source.text() != null) {
            onText.accept(source.text());
            return;
        }
        if (source.approximateSize() < BACKGROUND_THRESHOLD_CHARS) {
            try {
                onText.accept(source.resolve());
            } catch (Exception unreadable) {
                notifyError(project, "Could not read " + describe(source) + ": "
                      + ConverterNotifications.describe(unreadable));
            }
            return;
        }
        ProgressManager.getInstance().run(new Task.Backgroundable(project, title, true) {
            @Override public void run(@NotNull ProgressIndicator indicator) {
                indicator.setIndeterminate(true);
                final String text;
                try {
                    text = source.resolve();
                } catch (Exception unreadable) {
                    ApplicationManager.getApplication().invokeLater(
                          () -> notifyError(project, "Could not read " + describe(source) + ": "
                                + ConverterNotifications.describe(unreadable)),
                          project.getDisposed());
                    return;
                }
                // Cancelled while reading: the text was loaded or converted anyway.
                indicator.checkCanceled();
                ApplicationManager.getApplication().invokeLater(
                      () -> onText.accept(text), project.getDisposed());
            }
        });
    }

    // ── Convert straight to a scratch file ───────────────────────────────

    /**
     * Submenu listing every output format. Built dynamically so adding a format
     * to the pipeline does not mean adding another action to plugin.xml.
     */
    public static class ConvertToGroup extends DefaultActionGroup implements DumbAware {

        public ConvertToGroup() {
            setPopup(true);
            // A payload is written against the schema chosen in the tool window,
            // which a file in the Project view does not come with.
            for (String target : Formats.outputNames())
                if (!Formats.FMT_PROTO_PAYLOAD.equals(target) && !Formats.FMT_BUILDER.equals(target)
                      && !Formats.FMT_SCHEMA_POJO.equals(target)) add(new ConvertTo(target));
        }

        @Override public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.BGT;
        }

        @Override public void update(@NotNull AnActionEvent e) {
            java.util.List<VirtualFile> batch = selectedFiles(e);
            e.getPresentation().setEnabledAndVisible(e.getProject() != null
                  && (batch != null ? anyConvertible(batch) : isConvertible(e)));
        }
    }

    /**
     * Converts the context to one target format and opens the result as a
     * scratch file; several files selected at once are each converted and
     * written beside their source, see {@link ConverterBatch}.
     */
    public static class ConvertTo extends AnAction implements DumbAware {

        private final String target;

        ConvertTo(String target) {
            super(target);
            this.target = target;
        }

        @Override public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.BGT;
        }

        /**
         * Greys out the file's own format. It was offered, and picking it
         * reported that input and output were the same format. Only a format
         * the file name gives away is known here; sniffed content is not
         * read on every menu update.
         */
        @Override public void update(@NotNull AnActionEvent e) {
            java.util.List<VirtualFile> batch = selectedFiles(e);
            if (batch != null) {
                // Greyed out only when every file already is the target.
                boolean any = false;
                for (VirtualFile file : batch) any |= !target.equals(Formats.inputForFileName(file.getName()));
                e.getPresentation().setEnabled(any);
                return;
            }
            VirtualFile file = e.getData(CommonDataKeys.VIRTUAL_FILE);
            String own = file == null || file.isDirectory() ? null : Formats.inputForFileName(file.getName());
            e.getPresentation().setEnabled(!target.equals(own));
        }

        @Override public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            java.util.List<VirtualFile> batch = selectedFiles(e);
            if (project != null && batch != null) {
                if (!batch.isEmpty()) ConverterBatch.run(project, batch, target);
                return;
            }
            Source source = sourceFrom(e);
            if (project == null || source == null) return;

            withResolvedText(project, source, "Reading " + describe(source), text -> {
                String inputFormat = formatFor(source.name(), text);
                if (inputFormat == null) {
                    notifyError(project, "Could not determine the input format of "
                          + describe(source)
                          + ". Open it in the Be Water tool window to choose one.");
                    return;
                }
                if (inputFormat.equals(target)) {
                    notifyError(project, "Input and output format are both " + target + ".");
                    return;
                }
                // Conversion always runs off the EDT: even a modest document can
                // take real time through the POJO or cross-join paths.
                ProgressManager.getInstance().run(
                      new Task.Backgroundable(project, "Converting to " + target, true) {
                          @Override public void run(@NotNull ProgressIndicator indicator) {
                              indicator.setIndeterminate(true);
                              runConversion(project, source.name(), text, inputFormat, indicator);
                          }
                      });
            });
        }

        private void runConversion(Project project, String sourceName, String text,
              String inputFormat, ProgressIndicator indicator) {
            // Cancel on the progress bar only sets the indicator's flag, which
            // the conversion never reads: a CSV expansion ran to its end. The
            // interrupt is what the conversion stops for, delivered the way the
            // tool window delivers it and cleared before the thread goes back.
            ConversionRun run = new ConversionRun();
            run.tryStart();
            run.attachWorker();
            var watch = com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService()
                  .scheduleWithFixedDelay(() -> { if (indicator.isCanceled()) run.stop(); },
                        100, 100, java.util.concurrent.TimeUnit.MILLISECONDS);
            try {
                convertAndDeliver(project, sourceName, text, inputFormat, indicator);
            } finally {
                watch.cancel(false);
                run.detachWorker();
                run.finished();
            }
        }

        private void convertAndDeliver(Project project, String sourceName, String text,
              String inputFormat, ProgressIndicator indicator) {
            String result;
            try {
                ConversionPipeline pipeline = new ConversionPipeline();
                // The user's own choices, not DEFAULTS: converting from the
                // Project view otherwise read a semicolon CSV as comma-separated
                // and ignored Sort keys, Detect dates and Lombok, so the same
                // document converted differently depending on the entry point.
                // The subtree filter is deliberately not carried over — it
                // belongs to the document open in the panel.
                ConversionOptions options = ConverterSettings.options();
                // The document's own delimiter beats the remembered one: a
                // semicolon file read with the comma setting is one column wide.
                if (Formats.FMT_CSV.equals(inputFormat))
                    options = options.withCsvFormat(
                          ContextDecisions.csvFormatFor(sourceName, text, options.csvFormat()));
                String pivot = pipeline.normalizeToJson(text, inputFormat, options);
                indicator.checkCanceled();
                // The same row-count confirmation the tool window gives: this
                // path went straight to the Cartesian product, so a CROSS_JOIN
                // over a few nested arrays could run away with nothing asked.
                if (Formats.FMT_CSV.equals(target)) {
                    long estimate = pipeline.estimateCsvRows(pipeline.parseJson(pivot), options.csvMode());
                    if (estimate > ConverterSettings.rowWarningThreshold()
                          && !confirmRows(project, options.csvMode(), estimate)) return;
                    indicator.checkCanceled();
                }
                result = pipeline.renderFromJson(pivot, target, options);
                // Checked again: cancelling during the render used to do nothing
                // and the result was delivered anyway, so the progress bar
                // advertised a Cancel that did not cancel.
                indicator.checkCanceled();
            } catch (com.intellij.openapi.progress.ProcessCanceledException cancelled) {
                throw cancelled;
            } catch (java.util.concurrent.CancellationException cancelled) {
                return;   // the user cancelled: nothing to report
            } catch (Exception failure) {
                String message = ConverterNotifications.describe(failure);
                ApplicationManager.getApplication().invokeLater(
                      () -> notifyError(project, message), project.getDisposed());
                return;
            }
            String finalResult = result;
            deliver(project, sourceName, finalResult);
        }

        /** Asks on the EDT from the background task; false when declined or the project is gone. */
        private static boolean confirmRows(Project project, com.converter.core.CsvConverter.CsvMode mode,
              long estimate) {
            java.util.concurrent.atomic.AtomicBoolean proceed = new java.util.concurrent.atomic.AtomicBoolean(false);
            if (project.isDisposed()) return false;
            ApplicationManager.getApplication().invokeAndWait(() -> proceed.set(
                  ConverterDialogs.confirm(project, null, "Row Count Warning",
                        String.format("%s will produce ~%,d rows. Continue?", mode, estimate))));
            return proceed.get();
        }

        private void deliver(Project project, String sourceName, String finalResult) {
            // Guarded on the project, not the application: closing the project
            // mid-conversion otherwise reached CommandProcessor with a disposed
            // project, which surfaces as an IDE internal-error report while the
            // scratch file is never created.
            ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    // Declining the size confirmation is a choice, not a failure,
                    // so only a genuine refusal is reported.
                    ConverterScratchFiles.Result opened = ConverterScratchFiles
                          .openAsScratch(project, sourceName, target, finalResult);
                    if (!opened.declined() && !opened.created())
                        notifyError(project, "Could not create a scratch file for the "
                              + target + " result.");
                } catch (com.intellij.openapi.progress.ProcessCanceledException cancelled) {
                    throw cancelled;
                } catch (Throwable failure) {
                    // Escaping this runnable would reach IdeEventQueue and be
                    // reported as an IDE internal error rather than as ours.
                    notifyError(project, "Could not open the " + target + " result: "
                          + ConverterNotifications.describe(failure));
                }
            }, project.getDisposed());
        }
    }
}
