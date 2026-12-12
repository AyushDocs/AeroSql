package personal.projects.sqlite.utils;

import static java.nio.charset.StandardCharsets.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

import lombok.experimental.UtilityClass;
import personal.projects.sqlite.entities.Database.HeaderValue;
import personal.projects.sqlite.entities.Database.HeaderValue.NumericValue;
import personal.projects.sqlite.entities.Database.HeaderValue.StringValue;

@UtilityClass
public class DatabaseHeaderParser {

    private enum Field { BYTE, SHORT, INT }

    private static final Object[][] FIELDS = {
        {"magic", 0, Field.BYTE},
        {"pageSize", 16, Field.SHORT},
        {"writeVersion", 18, Field.BYTE},
        {"readVersion", 19, Field.BYTE},
        {"reservedSpace", 20, Field.BYTE},
        {"maxPayloadFrac", 21, Field.BYTE},
        {"minPayloadFrac", 22, Field.BYTE},
        {"leafPayloadFrac", 23, Field.BYTE},
        {"fileChangeCounter", 24, Field.INT},
        {"pageCount", 28, Field.INT},
        {"firstFreelistTrunkPage", 32, Field.INT},
        {"totalFreelistPages", 36, Field.INT},
        {"schemaCookie", 40, Field.INT},
        {"schemaFormat", 44, Field.INT},
        {"defaultCacheSize", 48, Field.INT},
        {"largestRootBtreePage", 52, Field.INT},
        {"textEncodingId", 56, Field.INT},
        {"userVersion", 60, Field.INT},
        {"incrementalVacuum", 64, Field.INT},
        {"applicationId", 68, Field.INT},
        {"reserved", 72, Field.BYTE},
        {"versionValidFor", 92, Field.INT},
        {"sqliteVersion", 96, Field.INT},
    };

    public static Map<String, HeaderValue> parse(byte[] headerBytes) {
        ByteBuffer buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN);
        Map<String, HeaderValue> headerMap = new HashMap<>();

        headerMap.put("magic", new StringValue(new String(headerBytes, 0,
                Math.min(16, headerBytes.length), US_ASCII)));

        for (var field : FIELDS) {
            String name = (String) field[0];
            if (name.equals("magic") || name.equals("reserved")) continue;

            int offset = (int) field[1];
            if (offset >= headerBytes.length) continue;

            long value = switch ((Field) field[2]) {
                case BYTE -> buf.get(offset) & 0xFF;
                case SHORT -> buf.getShort(offset) & 0xFFFF;
                case INT -> buf.getInt(offset);
            };
            headerMap.put(name, new NumericValue(value));
        }

        long pageSize = ((NumericValue) headerMap.getOrDefault("pageSize", new NumericValue(0))).value() & 0xFFFF;
        if (pageSize == 1) pageSize = 65536;
        headerMap.put("pageSize", new NumericValue(pageSize));

        return headerMap;
    }
}