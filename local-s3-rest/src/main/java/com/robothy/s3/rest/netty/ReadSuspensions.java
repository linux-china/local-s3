package com.robothy.s3.rest.netty;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * The handlers of a channel that suspended reading it, e.g. the decoder while the body of a request is written to a
 * file and the message handler while a request is handled, so that one of them doesn't resume reading while another
 * still needs it suspended. The channel reads while no handler suspends it.
 *
 * <p>Only accessed on the event loop of the channel.
 */
final class ReadSuspensions {

  private static final AttributeKey<ReadSuspensions> KEY =
      AttributeKey.valueOf(ReadSuspensions.class, "readSuspensions");

  private final Set<Object> suspenders = Collections.newSetFromMap(new IdentityHashMap<>());

  /**
   * Run whenever the channel reads again; {@code null} for nothing.
   */
  private Runnable resumed;

  private ReadSuspensions() {
  }

  /**
   * Stop reading the channel until {@code suspender} resumes it, and no other suspender still suspends it.
   *
   * @param channel the channel.
   * @param suspender the handler that suspends reading.
   */
  static void suspend(Channel channel, Object suspender) {
    of(channel).suspenders.add(suspender);
    channel.config().setAutoRead(false);
  }

  /**
   * Resume reading the channel, unless another suspender still suspends it, or {@code suspender} didn't suspend it.
   *
   * @param channel the channel.
   * @param suspender the handler that suspended reading.
   */
  static void resume(Channel channel, Object suspender) {
    ReadSuspensions suspensions = of(channel);
    if (suspensions.suspenders.remove(suspender) && suspensions.suspenders.isEmpty() && channel.isActive()) {
      channel.config().setAutoRead(true);
      if (suspensions.resumed != null) {
        suspensions.resumed.run();
      }
    }
  }

  /**
   * Whether another handler than the given one suspends reading the channel.
   *
   * @param channel the channel.
   * @param handler the handler that asks.
   */
  static boolean suspendedByAnother(Channel channel, Object handler) {
    Set<Object> suspenders = of(channel).suspenders;
    return suspenders.size() > (suspenders.contains(handler) ? 1 : 0);
  }

  /**
   * Run an action whenever the channel reads again, in the place of the one that was set before.
   *
   * @param channel the channel.
   * @param action the action, which may suspend reading again.
   */
  static void onResumed(Channel channel, Runnable action) {
    of(channel).resumed = action;
  }

  private static ReadSuspensions of(Channel channel) {
    ReadSuspensions suspensions = channel.attr(KEY).get();
    if (suspensions == null) {
      suspensions = new ReadSuspensions();
      channel.attr(KEY).set(suspensions);
    }
    return suspensions;
  }

}
