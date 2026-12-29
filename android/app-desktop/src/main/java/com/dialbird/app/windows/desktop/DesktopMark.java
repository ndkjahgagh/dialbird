package com.dialbird.app.windows.desktop;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;

/** The original 112-unit Dialbird-Play paths shared by native windows and offline packaging. */
public final class DesktopMark {
    private static final Color INK = new Color(0x0B141C);
    private static final Color TEAL = new Color(0x52D1E8);

    private DesktopMark() {}

    public static BufferedImage render(int width, int height, boolean plate) {
        return render(width, height, plate, !plate, TEAL);
    }

    /** Packaging only. Apple masks and artwork use the unoutlined mark on a known background. */
    public static BufferedImage brandMark(int size, Color color) {
        return render(size, size, false, false, color);
    }

    private static BufferedImage render(int width, int height, boolean plate, boolean outline, Color color) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            double side = Math.min(width, height);
            if (plate) {
                graphics.setColor(INK);
                double arc = side * 0.36;
                graphics.fill(new RoundRectangle2D.Double(0, 0, width, height, arc, arc));
                side *= side < 44 ? 0.86 : 0.78;
            }
            graphics.translate((width - side) / 2, (height - side) / 2);
            graphics.scale(side / 112.0, side / 112.0);

            Path2D.Double body = new Path2D.Double(Path2D.WIND_EVEN_ODD);
            body.moveTo(48.0, 26.2);
            body.curveTo(74.0, 26.2, 86.0, 27.1, 88.5, 43.6);
            body.lineTo(102.5, 50.2);
            body.quadTo(106.8, 52.4, 102.6, 55.2);
            body.lineTo(88.8, 62.2);
            body.curveTo(88.6, 84.8, 83.2, 89.9, 50.0, 89.9);
            body.curveTo(15.5, 89.9, 10.6, 84.4, 10.6, 58.9);
            body.curveTo(10.6, 33.4, 15.2, 26.2, 48.0, 26.2);
            body.closePath();
            Path2D.Double antenna = new Path2D.Double();
            antenna.moveTo(11.6, 18.9);
            antenna.lineTo(32.5, 31.8);
            antenna.lineTo(22.0, 7.6);
            Path2D.Double feet = new Path2D.Double();
            feet.moveTo(34.5, 87.0);
            feet.lineTo(28.7, 104.7);
            feet.moveTo(21.0, 101.1);
            feet.lineTo(30.9, 96.4);
            feet.lineTo(38.6, 101.4);
            feet.moveTo(63.4, 87.0);
            feet.lineTo(69.6, 104.7);
            feet.moveTo(60.1, 101.6);
            feet.lineTo(66.7, 96.4);
            feet.lineTo(77.1, 101.3);
            float unit = (float) (112.0 / side);
            float antennaWidth = Math.max(7f, unit);
            float footWidth = Math.max(6.2f, unit);
            if (outline) {
                // Outline the exterior before cutting the eye and play glyph. Keep both openings clear.
                float rim = Math.max(4f, 1.8f * unit);
                graphics.setColor(INK);
                graphics.setStroke(stroke(rim));
                graphics.draw(body);
                graphics.setStroke(stroke(antennaWidth + rim));
                graphics.draw(antenna);
                graphics.setStroke(stroke(footWidth + rim));
                graphics.draw(feet);
            }
            body.moveTo(36.3, 48.0);
            body.curveTo(36.3, 43.8, 39.8, 41.8, 43.4, 44.0);
            body.lineTo(61.3, 54.7);
            body.quadTo(67.8, 58.7, 61.3, 62.7);
            body.lineTo(43.4, 73.4);
            body.curveTo(39.8, 75.6, 36.3, 73.7, 36.3, 69.4);
            body.closePath();
            body.append(new Ellipse2D.Double(72.2, 37.2, 9.8, 9.8), false);
            graphics.setColor(color);
            graphics.fill(body);
            graphics.setStroke(stroke(antennaWidth));
            graphics.draw(antenna);
            graphics.setStroke(stroke(footWidth));
            graphics.draw(feet);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    private static BasicStroke stroke(float width) {
        return new BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);
    }
}
