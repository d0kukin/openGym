import ch.duartesantos.opengym.telemetry.Hrm;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import no.nordicsemi.android.ble.common.callback.hr.HeartRateMeasurementResponse;
import no.nordicsemi.android.ble.data.Data;

/** Compare the two HRS decoders on one hexadecimal notification per line, without logging samples. */
public final class NordicCheck {
    private static HeartRateMeasurementResponse decode(byte[] raw) {
        // Each notification needs a new response because invalid data changes its validity flag.
        var result = new HeartRateMeasurementResponse();
        // As in the Nordic JVM tests, no BluetoothDevice is needed to parse the payload.
        result.onDataReceived(null, new Data(raw.clone()));
        return result;
    }

    private static int compare(byte[] raw, int number) {
        var lab = Hrm.parse(raw);
        var ref = decode(raw);
        List<Integer> rr = ref.getRrIntervals() == null ? List.of() : ref.getRrIntervals();
        if (lab.error != null || !ref.isValid() || !Arrays.equals(raw, ref.getRawData().getValue())
                || lab.bpm != ref.getHeartRate() || !Objects.equals(lab.contact, ref.isSensorContactDetected())
                || !Objects.equals(lab.energyKj, ref.getEnergyExpanded())
                || !Arrays.stream(lab.rr).boxed().toList().equals(rr)) {
            throw new IllegalStateException("Invalid notification or mismatch at line " + number);
        }
        return lab.rr.length;
    }

    private static void checkMalformed(String hex, String expectedError, boolean nordicAccepts) {
        byte[] raw = HexFormat.of().parseHex(hex);
        if (!expectedError.equals(Hrm.parse(raw).error) || decode(raw).isValid() != nordicAccepts) {
            throw new IllegalStateException("Unexpected malformed-packet behavior for " + expectedError);
        }
    }

    public static void main(String[] args) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        int packets = 0, intervals = 0;
        String line;
        while ((line = input.readLine()) != null) {
            if (!line.matches("(?:[0-9a-fA-F]{2}){1,512}")) {
                throw new IllegalArgumentException("Expected hex at line " + (packets + 1));
            }
            intervals += compare(HexFormat.of().parseHex(line), ++packets);
        }
        if (packets == 0) throw new IllegalArgumentException("No HRS notifications");
        System.out.printf("Matched %d measurements and %d RR%n", packets, intervals);
        // The reference accepts a trailing octet after a complete RR or an otherwise complete BPM.
        checkMalformed("16480004FF", "odd_rr", true);
        checkMalformed("064811", "trailing_bytes", true);
        checkMalformed("1648", "empty_rr", false);
        checkMalformed("164801", "odd_rr", false);
        System.out.println("Checked 4 malformed examples (including 2 intentional differences)");
    }
}
