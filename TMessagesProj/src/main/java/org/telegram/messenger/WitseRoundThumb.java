package org.telegram.messenger;

import org.telegram.utils.roundvideo.RoundVideoRenderer;
import org.telegram.utils.roundvideo.RoundVideoTimeline;

/**
 * Small previews of Telegram 13.5's video messages. Their frame can hold two cameras side by side, so drawn as a plain
 * picture it is off-centre with a blank part; it has to be cut out by the message's display metadata, in its shape.
 */
public class WitseRoundThumb {

    /** Call next to setImage with the message the image shows, or null; anything but a shaped video message is drawn as usual. */
    public static void apply(ImageReceiver image, MessageObject message) {
        final RoundVideoTimeline timeline = message != null && message.isRoundVideo() && !message.hasMediaSpoilers() ? message.getRoundVideoTimeline(RoundVideoTimeline.DEFAULT_TIMEBASE) : null;
        if (timeline == null) {
            image.setBitmapPainter(null);
            return;
        }
        final RoundVideoRenderer renderer = new RoundVideoRenderer();
        renderer.setTime(timeline, 0);
        image.setBitmapPainter((canvas, bitmap, shader, frameTimeMs, alpha, orientation, invert) ->
            renderer.draw(canvas, bitmap, shader, image.getImageX(), image.getImageY(), image.getImageWidth(), alpha, orientation, invert));
    }
}
