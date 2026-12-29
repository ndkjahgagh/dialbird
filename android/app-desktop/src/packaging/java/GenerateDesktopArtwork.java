import com.dialbird.app.windows.desktop.DesktopMark;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/** Java 17 source launcher entry point. Only generated images enter packages. */
public final class GenerateDesktopArtwork {
    public static void main(String[] args) throws IOException {
        Path output = Files.createDirectories(Path.of(args[0]));
        Files.write(output.resolve("DialbirdDesktop.png"), png(512, 512));
        writeIco(output.resolve("DialbirdDesktop.ico"));
        writeIcns(output.resolve("DialbirdDesktop.icns"));
        Path tiles = Files.createDirectories(output.resolve("msix/Assets"));
        tile(tiles, "StoreLogo", 50, 50);
        tile(tiles, "Square44x44Logo", 44, 44);
        tile(tiles, "Square150x150Logo", 150, 150);
        tile(tiles, "Wide310x150Logo", 310, 150);
    }

    private static void tile(Path dir, String name, int width, int height) throws IOException {
        for (int scale : new int[]{100, 125, 150, 200, 400}) {
            String suffix = ".scale-" + scale;
            Files.write(dir.resolve(name + suffix + ".png"),
                    png((width * scale + 50) / 100, (height * scale + 50) / 100));
        }
    }

    private static byte[] png(int width, int height) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(DesktopMark.render(width, height, true), "PNG", bytes)) {
            throw new IOException("PNG writer unavailable");
        }
        return bytes.toByteArray();
    }

    private static void writeIco(Path file) throws IOException {
        int[] sizes = {16, 20, 24, 32, 40, 48, 64, 128, 256};
        ByteBuffer index = ByteBuffer.allocate(6 + 16 * sizes.length).order(ByteOrder.LITTLE_ENDIAN);
        index.putShort((short) 0).putShort((short) 1).putShort((short) sizes.length);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int size : sizes) {
            byte[] image = png(size, size);
            // ICO encodes the 256px width and height with zero bytes.
            index.put((byte) size).put((byte) size).putShort((short) 0);
            index.putShort((short) 1).putShort((short) 32);
            index.putInt(image.length).putInt(index.capacity() + data.size());
            data.write(image);
        }
        try (var out = Files.newOutputStream(file)) {
            out.write(index.array());
            data.writeTo(out);
        }
    }

    private static void writeIcns(Path file) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        DataOutputStream chunks = new DataOutputStream(payload);
        // Standard and Retina representations, including 512pt @2x.
        String[] types = {"icp4", "icp5", "icp6", "ic07", "ic08", "ic09", "ic10", "ic11", "ic12", "ic13", "ic14"};
        int[] sizes = {16, 32, 64, 128, 256, 512, 1024, 32, 64, 256, 512};
        for (int i = 0; i < types.length; i++) {
            byte[] image = png(sizes[i], sizes[i]);
            chunks.writeBytes(types[i]);
            chunks.writeInt(image.length + 8);
            chunks.write(image);
        }
        try (var out = new DataOutputStream(Files.newOutputStream(file))) {
            out.writeBytes("icns");
            out.writeInt(payload.size() + 8);
            payload.writeTo(out);
        }
    }
}
