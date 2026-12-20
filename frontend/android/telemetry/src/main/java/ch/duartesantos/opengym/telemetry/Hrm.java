package ch.duartesantos.opengym.telemetry;

/** Bluetooth HRS 2A37. The caller selects the characteristic before decoding. */
public final class Hrm {
    private Hrm() {}

    public static final class Packet {
        public final Integer flags, bpm, energyKj;
        public final Boolean contact;
        public final int[] rr;
        public final String error;

        private Packet(Integer flags, Integer bpm, Integer energy, Boolean contact, int[] rr, String error) {
            this.flags = flags;
            this.bpm = bpm;
            this.energyKj = energy;
            this.contact = contact;
            this.rr = rr;
            this.error = error;
        }

        /** Keep zero and lost-contact readings in the archive, hide them from the live UI and HRR. */
        public Integer validBpm() {
            return bpm == null || bpm == 0 || Boolean.FALSE.equals(contact) ? null : bpm;
        }

        public String quality() {
            if (error != null) return "malformed";
            if (Boolean.FALSE.equals(contact)) return "no_contact";
            if (bpm == 0) return "zero_bpm";
            return contact == null ? "contact_unknown" : "ok";
        }
    }

    private static Packet invalid(Integer flags, String reason) {
        return new Packet(flags, null, null, null, new int[0], reason);
    }

    private static int u16(byte[] raw, int offset) {
        return (raw[offset] & 255) | ((raw[offset + 1] & 255) << 8);
    }

    public static Packet parse(byte[] raw) {
        if (raw == null || raw.length == 0) return invalid(null, "missing_flags");
        int flags = raw[0] & 255;
        int pos = (flags & 1) == 0 ? 2 : 3;
        if (raw.length < pos) return invalid(flags, "short_bpm");
        int bpm = pos == 2 ? raw[1] & 255 : u16(raw, 1);
        Boolean contact = (flags & 4) == 0 ? null : (flags & 2) != 0;
        Integer energy = null;
        if ((flags & 8) != 0) {
            if (raw.length < pos + 2) return invalid(flags, "short_energy");
            energy = u16(raw, pos);
            pos += 2;
        }
        int tail = raw.length - pos;
        if ((flags & 16) == 0 && tail != 0) return invalid(flags, "trailing_bytes");
        if ((flags & 16) != 0 && tail == 0) return invalid(flags, "empty_rr");
        if ((tail & 1) != 0) return invalid(flags, "odd_rr");
        int[] rr = new int[tail / 2];
        for (int i = 0; i < rr.length; i++) rr[i] = u16(raw, pos + i * 2);
        return new Packet(flags, bpm, energy, contact, rr, null);
    }

    public static String batteryError(byte[] raw) {
        if (raw == null || raw.length != 1) return "wrong_length";
        return (raw[0] & 255) > 100 ? "out_of_range" : null;
    }

    public static Integer battery(byte[] raw) {
        return batteryError(raw) == null ? raw[0] & 255 : null;
    }

    public static double ms(long ticks) {
        return ticks * (1000.0 / 1024);
    }
}
