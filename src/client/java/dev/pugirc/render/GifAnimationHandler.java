package dev.pugirc.render;

import com.mojang.blaze3d.platform.NativeImage;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

public class GifAnimationHandler {
    private static final int MAX_FRAMES = 300;

    private final List<NativeImage> frames = new ArrayList<>();
    private final List<Integer> delays = new ArrayList<>();
    private int currentFrame = 0;
    private long lastFrameTime = 0;
    private boolean isLoaded = false;
    private int width = 0;
    private int height = 0;
    private boolean frameChanged = true;

    public static GifAnimationHandler loadFromFile(File file) {
        GifAnimationHandler handler = new GifAnimationHandler();
        try {
            handler.decodeGif(ImageIO.createImageInputStream(file));
            handler.isLoaded = !handler.frames.isEmpty();
        } catch (Exception e) {
            handler.close();
        }
        return handler;
    }

    public static GifAnimationHandler loadFromBytes(byte[] data) {
        GifAnimationHandler handler = new GifAnimationHandler();
        try {
            handler.decodeGif(ImageIO.createImageInputStream(new ByteArrayInputStream(data)));
            handler.isLoaded = !handler.frames.isEmpty();
        } catch (Exception e) {
            handler.close();
        }
        return handler;
    }

    private void decodeGif(ImageInputStream stream) throws IOException {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
        if (!readers.hasNext()) throw new IOException("No GIF readers found");

        ImageReader reader = readers.next();
        try {
            reader.setInput(stream);
            int numFrames = reader.getNumImages(true);
            int skipRate = numFrames > MAX_FRAMES ? (int) Math.ceil((double) numFrames / MAX_FRAMES) : 1;

            width = reader.getWidth(0);
            height = reader.getHeight(0);

            BufferedImage canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = canvas.createGraphics();
            BufferedImage previousFrame = null;

            for (int i = 0; i < numFrames; i++) {
                try {
                    IIOMetadata metadata = reader.getImageMetadata(i);
                    String disposal = getDisposalMethod(metadata);
                    int[] pos = getFramePosition(metadata);

                    BufferedImage frame = reader.read(i);
                    g.drawImage(frame, pos[0], pos[1], null);

                    boolean keep = (i == 0 || i == numFrames - 1 || skipRate <= 1 || i % skipRate == 0);
                    if (keep) {
                        BufferedImage copy = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
                        copy.createGraphics().drawImage(canvas, 0, 0, null);

                        frames.add(convertToNativeImage(copy));
                        int delay = extractDelay(metadata);
                        if (skipRate > 1) delay *= skipRate;
                        delays.add(delay);
                    }

                    if ("restoreToBackgroundColor".equals(disposal)) {
                        g.setComposite(java.awt.AlphaComposite.Clear);
                        g.fillRect(0, 0, width, height);
                        g.setComposite(java.awt.AlphaComposite.SrcOver);
                    } else if ("restoreToPrevious".equals(disposal) && previousFrame != null) {
                        g.drawImage(previousFrame, 0, 0, null);
                    }

                    if (previousFrame == null) previousFrame = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
                    previousFrame.createGraphics().drawImage(canvas, 0, 0, null);
                } catch (Exception ignored) {}
            }
            g.dispose();
        } finally {
            try { reader.dispose(); } catch (Exception ignored) {}
            if (stream != null) stream.close();
        }
    }

    private NativeImage convertToNativeImage(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        NativeImage ni = new NativeImage(w, h, true);
        int[] pixels = new int[w * h];
        img.getRGB(0, 0, w, h, pixels, 0, w);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int argb = pixels[row + x];
                ni.setPixelABGR(x, y, (argb & 0xFF00FF00) | ((argb & 0xFF) << 16) | ((argb >> 16) & 0xFF));
            }
        }
        return ni;
    }

    private int extractDelay(IIOMetadata metadata) {
        try {
            IIOMetadataNode root = (IIOMetadataNode) metadata.getAsTree(metadata.getNativeMetadataFormatName());
            IIOMetadataNode node = getNode(root, "GraphicControlExtension");
            if (node != null) return Integer.parseInt(node.getAttribute("delayTime")) * 10;
        } catch (Exception ignored) {}
        return 100;
    }

    private String getDisposalMethod(IIOMetadata metadata) {
        try {
            IIOMetadataNode root = (IIOMetadataNode) metadata.getAsTree(metadata.getNativeMetadataFormatName());
            IIOMetadataNode node = getNode(root, "GraphicControlExtension");
            if (node != null) return node.getAttribute("disposalMethod");
        } catch (Exception ignored) {}
        return "none";
    }

    private int[] getFramePosition(IIOMetadata metadata) {
        try {
            IIOMetadataNode root = (IIOMetadataNode) metadata.getAsTree(metadata.getNativeMetadataFormatName());
            IIOMetadataNode node = getNode(root, "ImageDescriptor");
            if (node != null) {
                return new int[]{
                    Integer.parseInt(node.getAttribute("imageLeftPosition")),
                    Integer.parseInt(node.getAttribute("imageTopPosition"))
                };
            }
        } catch (Exception ignored) {}
        return new int[]{0, 0};
    }

    private IIOMetadataNode getNode(IIOMetadataNode root, String name) {
        for (int i = 0; i < root.getLength(); i++) {
            if (root.item(i).getNodeName().equalsIgnoreCase(name))
                return (IIOMetadataNode) root.item(i);
        }
        return null;
    }

    public void update(float speedMultiplier) {
        if (!isLoaded || frames.size() <= 1) return;

        long now = System.currentTimeMillis();
        if (lastFrameTime == 0) { lastFrameTime = now; return; }

        int delay = delays.get(Math.min(currentFrame, delays.size() - 1));
        float adjusted = Math.max(10f, delay / Math.max(0.1f, speedMultiplier));
        long elapsed = now - lastFrameTime;

        if (elapsed >= adjusted) {
            currentFrame = (currentFrame + 1) % frames.size();
            frameChanged = true;
            lastFrameTime = elapsed >= adjusted * 2 ? now : lastFrameTime + (long) adjusted;
        }
    }

    public boolean hasFrameChanged() { return frameChanged; }
    public void markFrameUpdated() { frameChanged = false; }
    public NativeImage getCurrentFrame() { return isLoaded && !frames.isEmpty() ? frames.get(currentFrame) : null; }
    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public boolean isLoaded() { return isLoaded; }

    public void close() {
        for (NativeImage img : frames) img.close();
        frames.clear();
        delays.clear();
        isLoaded = false;
    }
}
