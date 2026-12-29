import com.dialbird.app.windows.desktop.DesktopMark;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/**
 * Offline packaging only. Run from the repository root with JDK 17.
 * javac -d build/brand android/app-desktop/src/main/java/com/dialbird/app/windows/desktop/DesktopMark.java apple/scripts/AppleArtwork.java
 * java -Djava.awt.headless=true -cp build/brand AppleArtwork
 * The shelf wordmark uses Arial Bold. Rasterize every scale from paths at its native size.
 */
public final class AppleArtwork {
    private static final Path CATALOG = Path.of("apple/Dialbird/Resources/Assets.xcassets");
    private static final Path TV = CATALOG.resolve("TVAppIcon.brandassets");
    private static final Color TEAL = new Color(0x52d1e8);

    private static void save(Path target, BufferedImage image) throws IOException {
        if (!ImageIO.write(image, "png", target.toFile())) throw new IOException(target.toString());
        System.out.printf("%s %d x %d alpha=%b%n", target, image.getWidth(), image.getHeight(),
            image.getColorModel().hasAlpha());
    }

    private static void centerMark(BufferedImage image, int size, Color color) {
        Graphics2D g = image.createGraphics();
        try {
            g.drawImage(DesktopMark.brandMark(size, color), (image.getWidth() - size) / 2,
                (image.getHeight() - size) / 2, null);
        } finally {
            g.dispose();
        }
    }

    private static BufferedImage background(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setPaint(new RadialGradientPaint(width / 2f, height / 2f, width * .60f,
                new float[]{0, 1}, new Color[]{new Color(0x122330), new Color(0x0a1118)}));
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        return image;
    }

    private static void shelf(int width, String folder, String name, Font font) throws IOException {
        BufferedImage image = background(width, 1440);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            Shape title = font.createGlyphVector(g.getFontRenderContext(), "Dialbird").getOutline();
            Rectangle bounds = title.getBounds();
            double left = (width - 440 - bounds.width) / 2.0;
            g.drawImage(DesktopMark.brandMark(370, TEAL), (int)left - 12, 535, null);
            g.translate(left + 440 - bounds.x, 712 - bounds.getCenterY());
            g.setColor(new Color(0xe7eff7));
            g.fill(title);
        } finally {
            g.dispose();
        }
        save(TV.resolve(folder).resolve(name), image);
    }

    public static void main(String[] args) throws IOException {
        Font font = new Font("Arial", Font.BOLD, 248);
        if (!font.getFamily().equalsIgnoreCase("Arial")) throw new IOException("Install Arial before exporting.");
        for (int scale = 2; scale <= 3; ++scale) {
            save(CATALOG.resolve("DialbirdMark.imageset/DialbirdMark@" + scale + "x.png"),
                DesktopMark.brandMark(256 * scale, TEAL));
        }
        BufferedImage dark = new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_ARGB);
        centerMark(dark, 800, TEAL);
        save(CATALOG.resolve("AppIcon.appiconset/AppIcon-Dark.png"), dark);
        BufferedImage tinted = new BufferedImage(1024, 1024, BufferedImage.TYPE_BYTE_GRAY);
        centerMark(tinted, 800, Color.WHITE);
        save(CATALOG.resolve("AppIcon.appiconset/AppIcon-Tinted.png"), tinted);
        shelf(3840, "Top Shelf Image.imageset", "topshelf@2x.png", font);
        shelf(4640, "Top Shelf Wide.imageset", "topshelf-wide@2x.png", font);
        for (int scale = 1; scale <= 2; ++scale) {
            BufferedImage tile = background(400 * scale, 400 * scale);
            centerMark(tile, 288 * scale, TEAL);
            save(Path.of("apple/DialbirdTopShelf/Resources/ShelfMark-" + scale + "x.png"), tile);
        }

        // Strip an unused alpha channel only when every original RGB sample is fully opaque.
        Path back = TV.resolve("App Icon.imagestack/Back.imagestacklayer/Content.imageset/back.png");
        BufferedImage input = ImageIO.read(back.toFile());
        if (input.getColorModel().hasAlpha()) {
            int w = input.getWidth(), h = input.getHeight();
            int[] pixels = input.getRGB(0, 0, w, h, null, 0, w);
            for (int pixel : pixels) {
                if ((pixel >>> 24) != 255) throw new IOException("Non-opaque back layer");
            }
            BufferedImage rgb = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            rgb.setRGB(0, 0, w, h, pixels, 0, w);
            save(back, rgb);
        }
    }
}
