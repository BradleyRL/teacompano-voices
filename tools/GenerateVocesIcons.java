import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.Ellipse2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * Centra y recorta directamente el ícono maestro de TEAcompaño: Voces (Opción B)
 * sin costuras en el fondo, generando google_play_icon_512x512.png,
 * drawable-nodpi/ic_launcher_adaptive.png y todas las densidades mipmap-* para Android.
 */
public class GenerateVocesIcons {
    public static void main(String[] args) throws Exception {
        File masterFile = new File("tools/master_icon_voces.jpg");
        File resDir = new File("app/src/main/res");

        BufferedImage src = ImageIO.read(masterFile);
        int w = src.getWidth();
        int h = src.getHeight();

        // Detectar el bounding box real del sujeto (burbuja + ondas)
        int minX = w, maxX = 0, minY = h, maxY = 0;
        for (int y = 20; y < h - 20; y++) {
            int bgLeft = src.getRGB(10, y);
            int bgRight = src.getRGB(w - 11, y);
            int bgR = (((bgLeft >> 16) & 0xFF) + ((bgRight >> 16) & 0xFF)) / 2;
            int bgG = (((bgLeft >> 8) & 0xFF) + ((bgRight >> 8) & 0xFF)) / 2;
            int bgB = ((bgLeft & 0xFF) + (bgRight & 0xFF)) / 2;

            for (int x = 20; x < w - 20; x++) {
                int rgb = src.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int diff = Math.abs(r - bgR) + Math.abs(g - bgG) + Math.abs(b - bgB);
                if (diff > 28) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }

        int subjW = Math.max(1, maxX - minX);
        int subjH = Math.max(1, maxY - minY);
        int subjSide = Math.max(subjW, subjH);
        double cx = (minX + maxX) / 2.0;
        double cy = (minY + maxY) / 2.0;

        // Recorte directo centrado para Google Play / mipmaps (sujeto ocupa ~78% del ancho/alto)
        BufferedImage playCrop = directCenteredCrop(src, cx, cy, (int) Math.round(subjSide / 0.78));
        BufferedImage play512 = resize(playCrop, 512, false, false);
        ImageIO.write(play512, "PNG", new File("google_play_icon_512x512.png"));

        // Recorte directo centrado para Adaptive Icon (432x432, sujeto ocupa ~65% dentro de la zona segura)
        BufferedImage adaptiveCrop = directCenteredCrop(src, cx, cy, (int) Math.round(subjSide / 0.65));
        BufferedImage adaptive432 = resize(adaptiveCrop, 432, false, false);
        File nodpiDir = new File(resDir, "drawable-nodpi");
        nodpiDir.mkdirs();
        ImageIO.write(adaptive432, "PNG", new File(nodpiDir, "ic_launcher_adaptive.png"));

        String[] folders = {"mipmap-mdpi", "mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi"};
        int[] sizes = {48, 72, 96, 144, 192};

        for (int i = 0; i < folders.length; i++) {
            File outDir = new File(resDir, folders[i]);
            outDir.mkdirs();
            int px = sizes[i];

            BufferedImage squircle = resize(playCrop, px, true, false);
            ImageIO.write(squircle, "PNG", new File(outDir, "ic_launcher.png"));

            BufferedImage round = resize(playCrop, px, false, true);
            ImageIO.write(round, "PNG", new File(outDir, "ic_launcher_round.png"));
        }
        System.out.println("Iconos centrados sin costuras generados correctamente.");
    }

    private static BufferedImage directCenteredCrop(BufferedImage src, double cx, double cy, int desiredSide) {
        int w = src.getWidth();
        int h = src.getHeight();
        int side = Math.min(desiredSide, Math.min(w, h));
        int x = (int) Math.round(cx - side / 2.0);
        int y = (int) Math.round(cy - side / 2.0);
        x = Math.max(0, Math.min(w - side, x));
        y = Math.max(0, Math.min(h - side, y));
        return src.getSubimage(x, y, side, side);
    }

    private static BufferedImage resize(BufferedImage src, int size, boolean roundedRect, boolean circle) {
        BufferedImage dst = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = dst.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        if (roundedRect) {
            float arc = size * 0.40f;
            g2.setClip(new RoundRectangle2D.Float(0, 0, size, size, arc, arc));
        } else if (circle) {
            g2.setClip(new Ellipse2D.Float(0, 0, size, size));
        }
        g2.drawImage(src, 0, 0, size, size, null);
        g2.dispose();
        return dst;
    }
}
