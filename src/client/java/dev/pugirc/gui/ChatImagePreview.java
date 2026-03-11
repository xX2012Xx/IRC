package dev.pugirc.gui;

import com.mojang.blaze3d.platform.NativeImage;
import dev.pugirc.render.GifAnimationHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ChatImagePreview {
    private static final ChatImagePreview INSTANCE = new ChatImagePreview();

    private static final Pattern URL_PATTERN = Pattern.compile("(https?://\\S+)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> IMAGE_EXTENSIONS = Set.of(".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp");
    private static final Pattern DISCORD_ATTACHMENT = Pattern.compile(
            "https?://(media\\.discordapp\\.net|cdn\\.discordapp\\.com)/attachments/", Pattern.CASE_INSENSITIVE);

    private static final int MAX_IMAGE_SIZE = 2048;
    private static final int PREVIEW_MAX_WIDTH = 300;
    private static final int PREVIEW_MAX_HEIGHT = 200;
    private static final int PREVIEW_PADDING = 6;
    private static final int PREVIEW_BG = 0xF0181818;
    private static final int PREVIEW_BORDER = 0xFF3A3A3A;

    // Current hover state — only one image loaded at a time
    private String currentUrl = null;
    private ResourceLocation currentTexture = null;
    private int[] currentDimensions = null;
    private GifAnimationHandler currentGif = null;
    private DynamicTexture currentGifTexture = null;
    private ResourceLocation currentGifTextureId = null;
    private CompletableFuture<Void> currentDownload = null;
    private boolean currentFailed = false;

    private ChatImagePreview() {}

    public static ChatImagePreview getInstance() { return INSTANCE; }

    // ==================== URL Detection ====================

    public static List<String> extractImageUrls(String text) {
        List<String> urls = new ArrayList<>();
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            String url = m.group(1);
            if (isImageUrl(url)) urls.add(url);
        }
        return urls;
    }

    public static boolean isImageUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase();
        for (String ext : IMAGE_EXTENSIONS) {
            if (lower.endsWith(ext) || lower.contains(ext + "?") || lower.contains(ext + "&")) return true;
        }
        if (DISCORD_ATTACHMENT.matcher(url).find()) return true;
        return lower.contains("i.imgur.com/") ||
               lower.contains("tenor.com/view/") || lower.contains("media.tenor.com/") ||
               lower.contains("giphy.com/gifs/") || lower.contains("media.giphy.com/") ||
               lower.contains("i.giphy.com/") || lower.contains("giphy.com/media/") ||
               lower.contains("prnt.sc/") || lower.contains("prntscr.com/") ||
               lower.contains("i.gyazo.com/") || lower.contains("i.pximg.net/") ||
               lower.contains("files.catbox.moe/");
    }

    private static boolean isGifUrl(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase();
        if (lower.endsWith(".gif") || lower.contains(".gif?") || lower.contains(".gif&")) return true;
        return lower.contains("tenor.com/view/") || lower.contains("media.tenor.com/") ||
               lower.contains("giphy.com/gifs/") || lower.contains("i.giphy.com/") ||
               lower.contains("media.giphy.com/");
    }

    // ==================== Hover Lifecycle ====================

    public void ensureLoaded(String url) {
        if (url == null) return;

        // Same URL already active
        if (url.equals(currentUrl)) return;

        // Different URL — release old, start new
        releaseCurrentPreview();
        currentUrl = url;
        currentFailed = false;

        if (isGifUrl(url)) loadGif(url);
        else loadStatic(url);
    }

    public void releaseIfNotHovering(String hoveredUrl) {
        if (currentUrl != null && !currentUrl.equals(hoveredUrl)) {
            releaseCurrentPreview();
        }
    }

    private void releaseCurrentPreview() {
        Minecraft mc = Minecraft.getInstance();

        if (currentDownload != null && !currentDownload.isDone()) {
            currentDownload.cancel(false);
        }
        currentDownload = null;

        if (currentTexture != null) {
            try { mc.getTextureManager().release(currentTexture); } catch (Exception ignored) {}
            currentTexture = null;
        }
        currentDimensions = null;

        if (currentGif != null) {
            try { currentGif.close(); } catch (Exception ignored) {}
            currentGif = null;
        }
        if (currentGifTextureId != null) {
            try { mc.getTextureManager().release(currentGifTextureId); } catch (Exception ignored) {}
            currentGifTextureId = null;
        }
        currentGifTexture = null;
        currentUrl = null;
        currentFailed = false;
    }

    // ==================== Loading ====================

    private void loadStatic(String url) {
        currentDownload = CompletableFuture.runAsync(() -> {
            try {
                byte[] data = downloadBytes(url);
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
                if (img == null || img.getWidth() > MAX_IMAGE_SIZE || img.getHeight() > MAX_IMAGE_SIZE) {
                    currentFailed = true;
                    return;
                }
                int w = img.getWidth(), h = img.getHeight();
                NativeImage ni = convertToNativeImage(img);
                String hash = md5(url);
                Minecraft.getInstance().execute(() -> {
                    if (!url.equals(currentUrl)) { ni.close(); return; }
                    try {
                        ResourceLocation texId = ResourceLocation.fromNamespaceAndPath("pugirc", "chat_preview/" + hash);
                        DynamicTexture tex = new DynamicTexture(() -> "ChatPreview " + url, ni);
                        Minecraft.getInstance().getTextureManager().register(texId, tex);
                        tex.upload();
                        currentTexture = texId;
                        currentDimensions = new int[]{w, h};
                    } catch (Exception e) {
                        ni.close();
                        currentFailed = true;
                    }
                });
            } catch (Exception e) {
                currentFailed = true;
            }
        });
    }

    private void loadGif(String url) {
        currentDownload = CompletableFuture.runAsync(() -> {
            try {
                byte[] data = downloadBytes(url);
                GifAnimationHandler handler = GifAnimationHandler.loadFromBytes(data);
                if (!handler.isLoaded()) {
                    handler.close();
                    currentFailed = true;
                    return;
                }
                Minecraft.getInstance().execute(() -> {
                    if (!url.equals(currentUrl)) { handler.close(); return; }
                    currentGif = handler;
                });
            } catch (Exception e) {
                currentFailed = true;
            }
        });
    }

    // ==================== Rendering ====================

    public void renderPreview(GuiGraphics ctx, String url, int anchorX, int anchorY) {
        if (url == null || currentFailed || !url.equals(currentUrl)) return;
        Minecraft mc = Minecraft.getInstance();
        int sw = mc.getWindow().getGuiScaledWidth(), sh = mc.getWindow().getGuiScaledHeight();

        if (isGifUrl(url)) renderGifPreview(ctx, url, anchorX, anchorY, sw, sh);
        else renderStaticPreview(ctx, url, anchorX, anchorY, sw, sh);
    }

    private void renderStaticPreview(GuiGraphics ctx, String url, int ax, int ay, int sw, int sh) {
        if (currentTexture == null || currentDimensions == null) { renderLoadingBox(ctx, ax, ay, sw, sh); return; }

        float scale = Math.min(Math.min((float) PREVIEW_MAX_WIDTH / currentDimensions[0], (float) PREVIEW_MAX_HEIGHT / currentDimensions[1]), 1f);
        int rw = (int) (currentDimensions[0] * scale), rh = (int) (currentDimensions[1] * scale);
        int bw = rw + PREVIEW_PADDING * 2, bh = rh + PREVIEW_PADDING * 2;
        int[] pos = calcPos(ax, ay, bw, bh, sw, sh);

        ctx.fill(pos[0], pos[1], pos[0] + bw, pos[1] + bh, PREVIEW_BG);
        drawBorder(ctx, pos[0], pos[1], bw, bh, PREVIEW_BORDER);
        ctx.blit(RenderPipelines.GUI_TEXTURED, currentTexture,
                pos[0] + PREVIEW_PADDING, pos[1] + PREVIEW_PADDING,
                0f, 0f, rw, rh, currentDimensions[0], currentDimensions[1], currentDimensions[0], currentDimensions[1]);
    }

    private void renderGifPreview(GuiGraphics ctx, String url, int ax, int ay, int sw, int sh) {
        if (currentGif == null || !currentGif.isLoaded()) { renderLoadingBox(ctx, ax, ay, sw, sh); return; }

        currentGif.update(1.0f);
        NativeImage frame = currentGif.getCurrentFrame();
        if (frame == null) return;

        int tw = currentGif.getWidth(), th = currentGif.getHeight();
        if (tw == 0 || th == 0) return;

        float scale = Math.min(Math.min((float) PREVIEW_MAX_WIDTH / tw, (float) PREVIEW_MAX_HEIGHT / th), 1f);
        int rw = (int) (tw * scale), rh = (int) (th * scale);
        int bw = rw + PREVIEW_PADDING * 2, bh = rh + PREVIEW_PADDING * 2;
        int[] pos = calcPos(ax, ay, bw, bh, sw, sh);

        String hash = md5(url);
        ResourceLocation frameId = ResourceLocation.fromNamespaceAndPath("pugirc", "chat_gif/" + hash);

        if (currentGifTexture == null) {
            try { Minecraft.getInstance().getTextureManager().release(frameId); } catch (Exception ignored) {}
            NativeImage copy = new NativeImage(tw, th, true);
            copy.copyFrom(frame);
            currentGifTexture = new DynamicTexture(() -> "ChatGIF " + url, copy);
            Minecraft.getInstance().getTextureManager().register(frameId, currentGifTexture);
            currentGifTexture.upload();
            currentGifTextureId = frameId;
        } else if (currentGif.hasFrameChanged()) {
            NativeImage existing = currentGifTexture.getPixels();
            if (existing != null) {
                existing.copyFrom(frame);
                currentGifTexture.upload();
                currentGif.markFrameUpdated();
            }
        }

        ctx.fill(pos[0], pos[1], pos[0] + bw, pos[1] + bh, PREVIEW_BG);
        drawBorder(ctx, pos[0], pos[1], bw, bh, PREVIEW_BORDER);
        ctx.blit(RenderPipelines.GUI_TEXTURED, frameId,
                pos[0] + PREVIEW_PADDING, pos[1] + PREVIEW_PADDING,
                0f, 0f, rw, rh, tw, th, tw, th);
    }

    private void renderLoadingBox(GuiGraphics ctx, int ax, int ay, int sw, int sh) {
        int bw = 80, bh = 30;
        int[] pos = calcPos(ax, ay, bw, bh, sw, sh);
        ctx.fill(pos[0], pos[1], pos[0] + bw, pos[1] + bh, PREVIEW_BG);
        drawBorder(ctx, pos[0], pos[1], bw, bh, PREVIEW_BORDER);

        int dots = (int) ((System.currentTimeMillis() / 400) % 4);
        String text = "\u00a7bLoading" + ".".repeat(dots);
        Minecraft mc = Minecraft.getInstance();
        int tw = mc.font.width(text);
        ctx.drawString(mc.font, text, pos[0] + (bw - tw) / 2, pos[1] + (bh - mc.font.lineHeight) / 2, 0xFF6699CC, false);
    }

    private int[] calcPos(int ax, int ay, int bw, int bh, int sw, int sh) {
        int px = ax + 8, py = ay - bh - 8;
        if (px + bw > sw) px = sw - bw - 2;
        if (px < 2) px = 2;
        if (py < 2) py = ay + 8;
        if (py + bh > sh) py = sh - bh - 2;
        return new int[]{px, py};
    }

    // ==================== Helpers ====================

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

    private String resolveDirectImageUrl(String urlString) {
        String lower = urlString.toLowerCase();

        if (lower.contains("giphy.com/gifs/")) {
            try {
                String path = urlString.substring(urlString.indexOf("giphy.com/gifs/") + 15);
                int q = path.indexOf('?');
                if (q > 0) path = path.substring(0, q);
                int lastDash = path.lastIndexOf('-');
                String gifId = lastDash >= 0 && lastDash < path.length() - 1 ? path.substring(lastDash + 1) : path;
                if (gifId.endsWith("/")) gifId = gifId.substring(0, gifId.length() - 1);
                if (!gifId.isEmpty()) return "https://i.giphy.com/media/" + gifId + "/giphy.gif";
            } catch (Exception ignored) {}
        }

        if (lower.contains("tenor.com/view/")) {
            try {
                String resolved = resolveViaOgImage(urlString);
                if (resolved != null) return resolved;
            } catch (Exception ignored) {}
        }

        return urlString;
    }

    private String resolveViaOgImage(String urlString) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create(urlString).toURL().openConnection();
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 PugIRC/1.0");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setInstanceFollowRedirects(true);
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[32768];
            int total = 0, r;
            while (total < buf.length && (r = in.read(buf, total, buf.length - total)) != -1) total += r;
            String html = new String(buf, 0, total, StandardCharsets.UTF_8);

            for (Pattern p : new Pattern[]{
                Pattern.compile("<meta\\s+[^>]*property=[\"']og:image[\"'][^>]*content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE),
                Pattern.compile("<meta\\s+[^>]*content=[\"']([^\"']+)[\"'][^>]*property=[\"']og:image[\"']", Pattern.CASE_INSENSITIVE)
            }) {
                Matcher m = p.matcher(html);
                if (m.find()) return m.group(1);
            }
        }
        return null;
    }

    private byte[] downloadBytes(String urlString) throws IOException {
        String resolved = resolveDirectImageUrl(urlString);
        HttpURLConnection conn = (HttpURLConnection) URI.create(resolved).toURL().openConnection();
        conn.setRequestProperty("User-Agent", "PugIRC/1.0");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setInstanceFollowRedirects(true);
        try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
            return out.toByteArray();
        }
    }

    private String md5(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("MD5").digest(text.getBytes());
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(text.hashCode());
        }
    }

    private void drawBorder(GuiGraphics ctx, int x, int y, int w, int h, int color) {
        ctx.fill(x, y, x + w, y + 1, color);
        ctx.fill(x, y + h - 1, x + w, y + h, color);
        ctx.fill(x, y, x + 1, y + h, color);
        ctx.fill(x + w - 1, y, x + w, y + h, color);
    }
}
