package io.github.awesomedog.soma.exec;

import io.github.awesomedog.soma.app.common.AppError;
import io.github.awesomedog.soma.app.common.DisplayFormat;
import io.github.awesomedog.soma.app.common.OutputFormat;
import io.github.awesomedog.soma.app.common.ProgressEvent;
import io.github.awesomedog.soma.app.common.Renderable;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public final class Invocation {

  private static final int PROGRESS_BAR_WIDTH = 30;
  private static final long PLAIN_PROGRESS_INTERVAL_NANOS = Duration.ofSeconds(1).toNanos();
  private static final long ETA_WARMUP_NANOS = Duration.ofSeconds(3).toNanos();
  private static final String AUTOWRAP_OFF = "\033[?7l";
  private static final String AUTOWRAP_ON = "\033[?7h";

  private final PrintWriter out;
  private final PrintWriter err;
  private final boolean tty;
  private final StringWriter stdoutCapture;
  private final StringWriter stderrCapture;
  private Object result;
  private AppError recordedError;
  private int progressLineWidth = -1;
  private ProgressEvent currentProgress;
  private long lastPlainProgressNanos;
  private long progressStartNanos;
  private long progressStartCompleted;
  private boolean autowrapOff;

  private Invocation(
      PrintWriter out,
      PrintWriter err,
      boolean tty,
      StringWriter stdoutCapture,
      StringWriter stderrCapture) {
    this.out = Objects.requireNonNull(out, "out");
    this.err = Objects.requireNonNull(err, "err");
    this.tty = tty;
    this.stdoutCapture = stdoutCapture;
    this.stderrCapture = stderrCapture;
  }

  public static Invocation cli(boolean tty) {
    return new Invocation(
        new PrintWriter(System.out, true), new PrintWriter(System.err, true), tty, null, null);
  }

  public static Invocation captured() {
    var stdout = new StringWriter();
    var stderr = new StringWriter();
    return new Invocation(
        new PrintWriter(stdout, true), new PrintWriter(stderr, true), false, stdout, stderr);
  }

  public PrintWriter out() {
    return out;
  }

  public PrintWriter err() {
    return err;
  }

  public boolean isTty() {
    return tty;
  }

  public boolean capturesOutput() {
    return stdoutCapture != null;
  }

  public Object result() {
    return result;
  }

  public AppError recordedError() {
    return recordedError;
  }

  public void emit(Renderable result, OutputFormat format) {
    finishProgress();
    Objects.requireNonNull(result, "result").render(Objects.requireNonNull(format, "format"), out);
    out.flush();
    this.result = result;
  }

  public void progress(ProgressEvent event) {
    Objects.requireNonNull(event, "event");
    if (event.completed() == null) {
      if (tty) {
        writeProgressLine(event.message());
      } else {
        err.println(event.message());
        err.flush();
      }
      return;
    }
    if (!sameProgress(event)) {
      progressStartNanos = System.nanoTime();
      progressStartCompleted = event.completed();
    }
    if (!tty) {
      writePlainProgress(event);
      return;
    }
    if (progressLineWidth >= 0 && !sameProgress(event)) {
      finishProgress();
    }
    currentProgress = event;
    var line =
        event.total() > 0 && event.unit() == ProgressEvent.WorkUnit.FILES
            ? filesLine(event)
            : progressLine(event);
    writeProgressLine(line);
    if (complete(event)) {
      finishProgress();
    }
  }

  public void finishProgress() {
    restoreAutowrap();
    if (tty && progressLineWidth >= 0) {
      err.println();
      err.flush();
    }
    progressLineWidth = -1;
    currentProgress = null;
    lastPlainProgressNanos = 0;
  }

  public void recordError(AppError error) {
    recordedError = Objects.requireNonNull(error, "error");
  }

  public String stdout() {
    return captured(stdoutCapture, out, "stdout");
  }

  public String stderr() {
    return captured(stderrCapture, err, "stderr");
  }

  private static String captured(StringWriter capture, PrintWriter writer, String stream) {
    if (capture == null) {
      throw new IllegalStateException(stream + " is not captured for CLI invocations");
    }
    writer.flush();
    return capture.toString();
  }

  private void writePlainProgress(ProgressEvent event) {
    var nowNanos = System.nanoTime();
    var notChanged = sameProgress(event);
    var complete = complete(event);
    if (notChanged
        && !complete
        && nowNanos - lastPlainProgressNanos < PLAIN_PROGRESS_INTERVAL_NANOS) {
      return;
    }
    currentProgress = complete ? null : event;
    lastPlainProgressNanos = nowNanos;
    err.println(plainProgressLine(event));
    err.flush();
  }

  private boolean sameProgress(ProgressEvent event) {
    return currentProgress != null
        && currentProgress.unit() == event.unit()
        && Objects.equals(currentProgress.total(), event.total());
  }

  private void writeProgressLine(String line) {
    if (tty) {
      err.print(AUTOWRAP_OFF);
      autowrapOff = true;
    }
    err.print('\r');
    err.print(line);
    if (progressLineWidth > line.length()) {
      err.print(" ".repeat(progressLineWidth - line.length()));
    }
    err.flush();
    restoreAutowrap();
    progressLineWidth = line.length();
  }

  private void restoreAutowrap() {
    if (tty && autowrapOff) {
      err.print(AUTOWRAP_ON);
      err.flush();
      autowrapOff = false;
    }
  }

  private String plainProgressLine(ProgressEvent event) {
    var label = event.message();
    var total = event.total();
    if (event.unit() == ProgressEvent.WorkUnit.FILES && total > 0) {
      return filesLine(event);
    }
    var line = label + ": " + measure(event);
    return total > 0
        ? line + " (" + (int) (fraction(event) * 100) + "%)" + etaSuffix(event)
        : line + etaSuffix(event);
  }

  private String filesLine(ProgressEvent event) {
    var prefix = String.format(Locale.ROOT, "[%2d/%d]  ", event.completed(), event.total());
    var eta = etaText(event);
    return prefix + (eta.isEmpty() ? "" : eta + "   ") + event.message();
  }

  private String progressLine(ProgressEvent event) {
    var line = new StringBuilder("  ").append(event.message()).append("  ");
    if (event.total() > 0) {
      var fraction = fraction(event);
      line.append(progressBar(fraction));
      line.append(
          String.format(Locale.ROOT, "  %3d%%  %s", (int) (fraction * 100), measure(event)));
    } else {
      line.append(measure(event));
    }
    return line.toString() + etaSuffix(event);
  }

  private String etaSuffix(ProgressEvent event) {
    var eta = etaText(event);
    return eta.isEmpty() ? "" : "  " + eta;
  }

  private String etaText(ProgressEvent event) {
    var done = event.completed() - progressStartCompleted;
    var left = event.total() - event.completed();
    var elapsed = System.nanoTime() - progressStartNanos;
    if (done < 2 || left <= 0 || elapsed < ETA_WARMUP_NANOS) {
      return "";
    }
    var millis = TimeUnit.NANOSECONDS.toMillis(elapsed) * left / done;
    return "~" + DisplayFormat.duration(millis) + " left";
  }

  private static String measure(ProgressEvent event) {
    var completed = event.completed();
    var total = event.total();
    if (event.unit() == ProgressEvent.WorkUnit.BYTES) {
      return total > 0
          ? DisplayFormat.bytes(completed) + " / " + DisplayFormat.bytes(total)
          : DisplayFormat.bytes(completed);
    }
    var label = event.unit().name().toLowerCase(Locale.ROOT);
    return total > 0 ? completed + " / " + total + " " + label : completed + " " + label;
  }

  private static String progressBar(double fraction) {
    var filled = (int) (fraction * PROGRESS_BAR_WIDTH);
    var remaining =
        filled == PROGRESS_BAR_WIDTH ? "" : ">" + " ".repeat(PROGRESS_BAR_WIDTH - filled - 1);
    return "[" + "=".repeat(filled) + remaining + "]";
  }

  private static boolean complete(ProgressEvent event) {
    return event.total() >= 0 && event.completed() >= event.total();
  }

  private static double fraction(ProgressEvent event) {
    return event.total() <= 0 ? 0 : Math.min(1, (double) event.completed() / event.total());
  }
}
