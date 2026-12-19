package mod.kelvinlby.opencrafter.encoder.client;

import mod.kelvinlby.opencrafter.encoder.format.Rec;

import java.util.List;

/**
 * Everything the recorded client sent during one of its ticks, in order, up to and including its
 * {@code ClientTickEnd}, still undecoded.
 *
 * @param micros receipt time on input to {@link TickSchedule}, reconstructed tick time on output
 */
record TickGroup(long micros, List<Rec> records) {
}
