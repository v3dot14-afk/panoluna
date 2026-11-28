import com.panoluna.app.camera.PanoPlan;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Создаёт шаблоны внешней обработки тем же кодом, что используется приложением.
 * Файлы в templates/ и dist/ совпадают с теми, которые приложение экспортирует на телефон.
 * При каждой сборке формируется только один набор: панорама из 26 кадров.
 */
public final class ExportTemplates {

    public static void main(String[] args) throws Exception {
        File templates = new File(args[0]);
        File dist = new File(args[1]);
        File ptgui = new File(templates, "ptgui");
        File pano2vr = new File(templates, "pano2vr");
        ptgui.mkdirs();
        pano2vr.mkdirs();
        dist.mkdirs();

        // Основной план: 26 кадров, два добавочных в средних рядах у края стыка.
        PanoPlan plan = PanoPlan.shot26();

        String job = "PanoLuna_26shots";
        write(new File(ptgui, job + ".pts"), plan.toPtGuiTemplate(job));
        write(new File(ptgui, job + ".papywizard.xml"), plan.toPapywizardXml());
        write(new File(pano2vr, job + ".p2vr"),
                plan.toPano2vrProject(job + "_equirectangular.jpg"));

        // Все файлы проекта в одной папке.
        File jobDir = new File(dist, job);
        jobDir.mkdirs();
        write(new File(jobDir, job + ".pts"), plan.toPtGuiTemplate(job));
        write(new File(jobDir, job + ".papywizard.xml"), plan.toPapywizardXml());
        write(new File(jobDir, job + ".p2vr"),
                plan.toPano2vrProject(job + "_equirectangular.jpg"));
        write(new File(jobDir, "README.txt"), readme(plan));

        System.out.println("template scritti in " + templates + " e " + dist);
    }

    private static String readme(PanoPlan plan) {
        StringBuilder sb = new StringBuilder();
        sb.append("PanoLuna - работа из ").append(plan.size()).append(" снимков\n");
        sb.append("Камера: Insta360 Luna Ultra, объектив 1x\n");
        sb.append("Базовая сетка: ").append(plan.getRows()).append(" строк x ")
                .append(plan.getColumns()).append(" столбцов + 2 кадра перекрытия у стыка\n");
        sb.append("Перекрытие: ").append(plan.getOverlapPercent()).append("%\n");
        sb.append("Наклон: ").append(plan.getTiltBottom()).append(" .. ")
                .append(plan.getTiltTop()).append(" градусов\n\n");
        sb.append("1) PTGui: откройте проект PanoLuna_26shots.pts\n");
        sb.append("   и перетащите ").append(plan.size())
                .append(" фотографии: углы pan/pitch уже заданы по индексу.\n");
        sb.append("   Выходной файл: равнопромежуточная панорама 27654x13827 (2:1).\n\n");
        sb.append("2) Pano2VR: два способа.\n");
        sb.append("   a) проект PanoLuna_26shots.p2vr, указывающий на равнопромежуточную панораму\n");
        sb.append("      после сборки в PTGui (переименуйте её в PanoLuna_26shots_equirectangular.jpg).\n");
        sb.append("   b) Pro > File > Import Papywizard, с PanoLuna_26shots.papywizard.xml.\n");
        return sb.toString();
    }

    private static void write(File file, String content) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        out.write(content.getBytes("UTF-8"));
        out.close();
        System.out.println("  " + file);
    }
}
