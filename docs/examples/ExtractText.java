import com.truesight.report.ReportTextExtractor;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Writes a filing's plain text as the app extracts it, so that measuring uses the app's own code. Used by
 * measure_forty_f.py: java -cp "backend/target/classes;jsoup.jar" docs/examples/ExtractText.java in.htm out.txt
 */
public class ExtractText {

    public static void main(String[] args) throws Exception {
        Files.writeString(Path.of(args[1]), ReportTextExtractor.extract(Files.readString(Path.of(args[0]))));
    }
}
