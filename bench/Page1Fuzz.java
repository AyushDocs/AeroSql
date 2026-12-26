import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import personal.projects.sqlite.entities.*;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.recovery.DatabaseRecovery;

public class Page1Fuzz {
    static final int ALPHA_ROWS=800, BETA_ROWS=300, OVERFLOW_ROWS=3;
    static final int ORIGINAL_ROWS = ALPHA_ROWS + OVERFLOW_ROWS + BETA_ROWS;
    static void exec(Database db,String sql){ var r=db.execute(SqlParser.parse(sql).get(0)); if(!r.success()) throw new RuntimeException(sql+" -> "+r.output()); }
    static int rootPage(Database db,String table){ BTreeReader reader=new BTreeReader(db.memoryMap(),db.pageSize()); for (BTreeReader.Row row: reader.readTable(1)){ if(row.columns().size()>=4 && table.equals(row.columns().get(2))) return ((Number)row.columns().get(3)).intValue(); } throw new RuntimeException("no "+table); }

    static byte[] buildBase(Path dir) throws Exception {
        Path db = dir.resolve("base.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE alpha(id INTEGER, v TEXT)");
            exec(database, "CREATE INDEX idx_alpha_v ON alpha(v)");
            exec(database, "CREATE TABLE beta(id INTEGER, n INTEGER)");
            BTreeWriter writer = new BTreeWriter(database);
            int alphaRoot = rootPage(database, "alpha");
            int betaRoot = rootPage(database, "beta");
            int indexRoot = -1;
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            for (BTreeReader.Row row : reader.readTable(1)) { if (row.columns().size() >= 4 && "idx_alpha_v".equals(row.columns().get(1))) indexRoot = ((Number) row.columns().get(3)).intValue(); }
            for (long i = 1; i <= ALPHA_ROWS; i++) { String v="a-"+i+"-"+"x".repeat(50); writer.insertRowWithId(alphaRoot,i,Arrays.asList(i,v)); writer.insertIndexKey(indexRoot,List.of(v),i); }
            for (long i = 1; i <= OVERFLOW_ROWS; i++) { String v="overflow-"+i+"-"+"O".repeat(20000); long id=ALPHA_ROWS+i; writer.insertRowWithId(alphaRoot,id,Arrays.asList(id,v)); writer.insertIndexKey(indexRoot,List.of(v),id); }
            for (long i = 1; i <= BETA_ROWS; i++) { writer.insertRowWithId(betaRoot,i,Arrays.asList(i,i*7)); }
        }
        return Files.readAllBytes(db);
    }

    record Corruption(int index,String description,byte[] data){}
    static Corruption nextCorruption(Random rnd, byte[] base, int index) {
        // Targeted page-1 fuzz: every mutation is confined to the first 4096 bytes.
        byte[] data = base.clone(); int kind = rnd.nextInt(4); String desc;
        int page1 = Math.min(4096, data.length);
        switch (kind) {
            case 0 -> { int flips=1+rnd.nextInt(16); StringBuilder sb=new StringBuilder(); for(int k=0;k<flips;k++){ int pos=rnd.nextInt(page1); data[pos]^=(byte)(1+rnd.nextInt(255)); sb.append(pos).append(','); } desc="p1-byte-flips["+sb+"]"; }
            case 1 -> { int len=1+rnd.nextInt(page1); int start=rnd.nextInt(Math.max(1,page1-len+1)); Arrays.fill(data,start,Math.min(page1,start+len),(byte)0); desc="p1-zeroed[start="+start+",len="+len+"]"; }
            case 2 -> { int keep=rnd.nextInt(page1+1); data=Arrays.copyOf(data,keep); desc="p1-truncated[keep="+keep+"]"; }
            default -> { int region=rnd.nextInt(4);
                if(region==0){ Arrays.fill(data,0,Math.min(100,data.length),(byte)0); desc="p1-header-zeroed"; }
                else if(region==1 && data.length>18){ data[16]=(byte)rnd.nextInt(256); data[17]=(byte)rnd.nextInt(256); desc="p1-pagesize-random"; }
                else if(region==2 && data.length>100){ data[100]=(byte)rnd.nextInt(256); desc="p1-btree-header-byte-random"; }
                else { int s=100+rnd.nextInt(200); Arrays.fill(data,s,Math.min(page1,s+50),(byte)0); desc="p1-btree-header-zeroed[start="+s+"]"; } }
        }
        return new Corruption(index, desc, data);
    }

    static class Orig {
        Map<Long, List<Object>> alpha = new LinkedHashMap<>();
        Map<Long, List<Object>> beta = new LinkedHashMap<>();
    }
    static Orig buildOrig() {
        Orig o = new Orig();
        for (long i=1;i<=ALPHA_ROWS;i++) { String v="a-"+i+"-"+"x".repeat(50); o.alpha.put(i, Arrays.asList(i,v)); }
        for (long i=1;i<=OVERFLOW_ROWS;i++) { String v="overflow-"+i+"-"+"O".repeat(20000); long id=ALPHA_ROWS+i; o.alpha.put(id, Arrays.asList(id,v)); }
        for (long i=1;i<=BETA_ROWS;i++) o.beta.put(i, Arrays.asList(i,i*7));
        return o;
    }
    static List<Object> normalize(List<Object> l){ List<Object> out=new ArrayList<>(); for(Object v:l){ if(v instanceof Number n && !(v instanceof Double) && !(v instanceof Float)) out.add(Long.valueOf(n.longValue())); else out.add(v);} return out; }

    static List<String> sqlLines(String bin, Path db, String sql) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(bin, db.toString(), sql);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        boolean ok = p.waitFor(30, TimeUnit.SECONDS);
        if (!ok) { p.destroyForcibly(); return List.of("<TIMEOUT>"); }
        String s = new String(out, java.nio.charset.StandardCharsets.UTF_8).trim();
        if (p.exitValue() != 0) return List.of("<ERR:"+p.exitValue()+":"+s.replace('\n',' ')+">");
        if (s.isEmpty()) return List.of();
        return Arrays.asList(s.split("\n"));
    }

    static String runRecover(String bin, Path damaged, Path outDb) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(bin, damaged.toString(), ".recover");
        pb.redirectErrorStream(false);
        Process p = pb.start();
        byte[] sqlBytes = p.getInputStream().readAllBytes();
        byte[] err = p.getErrorStream().readAllBytes();
        boolean ok = p.waitFor(30, TimeUnit.SECONDS);
        if (!ok) { p.destroyForcibly(); return "TIMEOUT"; }
        if (p.exitValue() != 0) return "RECOVER_ERR:" + new String(err, java.nio.charset.StandardCharsets.UTF_8).trim().replace('\n',' ');
        Files.deleteIfExists(outDb);
        ProcessBuilder pb2 = new ProcessBuilder(bin, outDb.toString());
        pb2.redirectErrorStream(true);
        Process p2 = pb2.start();
        p2.getOutputStream().write(sqlBytes);
        p2.getOutputStream().close();
        String out = new String(p2.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        boolean ok2 = p2.waitFor(30, TimeUnit.SECONDS);
        if (!ok2) { p2.destroyForcibly(); return "IMPORT_TIMEOUT"; }
        if (p2.exitValue() != 0) return "IMPORT_ERR:"+out.replace('\n',' ');
        return "OK";
    }

    // returns [namedPresent, altered, missing, lostCount, lostMatched, lostAlteredOrUnknown]
    static boolean lostMatchesOrig(long id, List<Object> vals, Orig orig) {
        List<Object> a = orig.alpha.get(id);
        if (a != null && Objects.equals(normalize(vals), normalize(a))) return true;
        List<Object> b = orig.beta.get(id);
        return b != null && Objects.equals(normalize(vals), normalize(b));
    }

    static int[] compareDetailed(Path recovered, Orig orig) {
        int recoveredRows=0, altered=0, missing=0, lost=0, lostMatched=0, lostAltered=0;
        try (Database db = Database.open(recovered.toString())) {
            BTreeReader reader = new BTreeReader(db.memoryMap(), db.pageSize());
            Map<String,Integer> roots = new HashMap<>();
            for (BTreeReader.Row row : reader.readTable(1)) {
                if (row.columns().size()>=4 && "table".equals(row.columns().get(0))) {
                    roots.put(String.valueOf(row.columns().get(2)), ((Number)row.columns().get(3)).intValue());
                }
            }
            for (var entry : List.of(Map.entry("alpha", orig.alpha), Map.entry("beta", orig.beta))) {
                String name=entry.getKey(); Map<Long,List<Object>> o=entry.getValue();
                Map<Long,List<Object>> got = new HashMap<>();
                if (roots.containsKey(name)) {
                    try { for (BTreeReader.Row r : reader.readTable(roots.get(name))) got.put(r.rowId(), r.columns()); } catch(Throwable t) { }
                }
                for (var e : o.entrySet()) {
                    List<Object> g = got.get(e.getKey());
                    if (g == null) missing++; else { recoveredRows++; if (!Objects.equals(normalize(g), normalize(e.getValue()))) altered++; }
                }
            }
            if (roots.containsKey("lost_and_found")) {
                try {
                    List<BTreeReader.Row> lostRows = reader.readTable(roots.get("lost_and_found"));
                    lost = lostRows.size();
                    for (BTreeReader.Row r : lostRows) {
                        List<Object> cols = r.columns();
                        if (cols.size() < 5) { lostAltered++; continue; }
                        Object idObj = cols.get(3);
                        if (!(idObj instanceof Number)) { lostAltered++; continue; }
                        long id = ((Number) idObj).longValue();
                        List<Object> vals = new ArrayList<>(cols.subList(4, cols.size()));
                        // drop trailing null padding beyond nfield
                        Object nf = cols.get(2);
                        int nfield = nf instanceof Number ? ((Number) nf).intValue() : vals.size();
                        while (vals.size() > nfield) vals.remove(vals.size() - 1);
                        if (lostMatchesOrig(id, vals, orig)) lostMatched++; else lostAltered++;
                    }
                } catch(Throwable t) { lost = -1; }
            }
        } catch (Throwable t) { return new int[]{-1,-1,-1,-1,-1,-1}; }
        return new int[]{recoveredRows, altered, missing, lost, lostMatched, lostAltered};
    }

    static long parseLong(String s){ s=s.trim(); try { return Long.parseLong(s);} catch(Exception e){ try { return (long) Double.parseDouble(s);} catch(Exception e2){ return Long.MIN_VALUE; } } }

    // returns [namedPresent, altered, missing, lostCount, lostMatched, lostAlteredOrUnknown]
    static int[] compareSqlite(String bin, Path recovered, Orig orig) throws Exception {
        int recoveredRows=0, altered=0, missing=0, lost=0, lostMatched=0, lostAltered=0;
        List<String> tables = sqlLines(bin, recovered, "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name;");
        Set<String> tset = new HashSet<>(tables);
        for (var entry : List.of(Map.entry("alpha", orig.alpha), Map.entry("beta", orig.beta))) {
            String name=entry.getKey(); Map<Long,List<Object>> o=entry.getValue();
            Map<Long,List<Object>> got = new HashMap<>();
            if (tset.contains(name)) {
                List<String> lines = sqlLines(bin, recovered, "SELECT rowid, * FROM \""+name+"\" ORDER BY rowid;");
                if (lines.size()==1 && (lines.get(0).startsWith("<ERR:")||lines.get(0).startsWith("<TIMEOUT>"))) { missing += o.size(); continue; }
                for (String line : lines) {
                    if (line.isEmpty()) continue;
                    String[] parts = line.split("\\|", -1);
                    try {
                        long rowid = Long.parseLong(parts[0].trim());
                        if (name.equals("alpha") && parts.length>=3) got.put(rowid, Arrays.asList(parseLong(parts[1]), parts[2]));
                        else if (name.equals("beta") && parts.length>=3) got.put(rowid, Arrays.asList(parseLong(parts[1]), parseLong(parts[2])));
                    } catch(Exception e) { }
                }
            }
            for (var e : o.entrySet()) {
                List<Object> g = got.get(e.getKey());
                if (g == null) missing++; else { recoveredRows++; if (!Objects.equals(normalize(g), normalize(e.getValue()))) altered++; }
            }
        }
        if (tset.contains("lost_and_found")) {
            List<String> lines = sqlLines(bin, recovered, "SELECT * FROM lost_and_found;");
            if (lines.size()==1 && (lines.get(0).startsWith("<ERR:")||lines.get(0).startsWith("<TIMEOUT>"))) {
                lost = -1;
            } else {
                lost = lines.size();
                for (String line : lines) {
                    if (line.isEmpty()) continue;
                    String[] parts = line.split("\\|", -1);
                    // rootpgno|pgno|nfield|id|c0|c1...
                    if (parts.length < 6) { lostAltered++; continue; }
                    long id = parseLong(parts[3]);
                    int nfield; try { nfield = Integer.parseInt(parts[2].trim()); } catch(Exception e) { nfield = parts.length - 4; }
                    List<Object> candText = new ArrayList<>();
                    List<Object> candNum = new ArrayList<>();
                    for (int k = 0; k < nfield && 4 + k < parts.length; k++) {
                        candText.add(k == 0 ? parseLong(parts[4 + k]) : parts[4 + k]);
                        candNum.add(parseLong(parts[4 + k]));
                    }
                    if (lostMatchesOrig(id, candText, orig) || lostMatchesOrig(id, candNum, orig)) lostMatched++;
                    else lostAltered++;
                }
            }
        }
        return new int[]{recoveredRows, altered, missing, lost, lostMatched, lostAltered};
    }

    static double pct(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return 0; double idx = p * (sorted.size() - 1); int lo = (int) Math.floor(idx); int hi = (int) Math.ceil(idx);
        if (lo == hi) return sorted.get(lo); return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (idx - lo);
    }

    public static void main(String[] args) throws Exception {
        long seed = Long.parseLong(args[0]); int cases = Integer.parseInt(args[1]); String sqliteBin = args.length>2 ? args[2] : "sqlite3";
        Path dir = Files.createTempDirectory("step2"); byte[] base = buildBase(dir); Orig orig = buildOrig(); Random rnd = new Random(seed);
        List<Double> aeroFracs = new ArrayList<>(); List<Double> sqlFracs = new ArrayList<>();
        List<Integer> aeroFewer = new ArrayList<>(); List<Integer> aeroEmptySqlFound = new ArrayList<>();
        long aeroLostMatchedTotal=0, aeroLostAlteredTotal=0, sqlLostMatchedTotal=0, sqlLostAlteredTotal=0;
        long aeroAltTotal=0, aeroMissTotal=0, sqlAltTotal=0, sqlMissTotal=0;
        for (int i=0;i<cases;i++) {
            Corruption c = nextCorruption(rnd, base, i);
            Path damaged = dir.resolve("d.db"); Path aeroOut = dir.resolve("a.db"); Path sqlOut = dir.resolve("s.db");
            Files.write(damaged, c.data());
            int[] a; boolean aeroEmpty=false;
            try { DatabaseRecovery.RecoveryReport report = DatabaseRecovery.recover(damaged, aeroOut); a = compareDetailed(aeroOut, orig); aeroEmpty = (report.rows() == 0); }
            catch(Throwable t) { a = new int[]{-1,-1,-1,-1,-1,-1}; }
            int[] s; String sqlStatus;
            try { sqlStatus = runRecover(sqliteBin, damaged, sqlOut); if ("OK".equals(sqlStatus)) s = compareSqlite(sqliteBin, sqlOut, orig); else s = new int[]{0,0,ORIGINAL_ROWS,0,0,0}; }
            catch(Throwable t) { sqlStatus = "EX:"+t.getMessage(); s = new int[]{0,0,ORIGINAL_ROWS,0,0,0}; }
            if (a[4] > 0) aeroLostMatchedTotal += a[4];
            if (a[5] > 0) aeroLostAlteredTotal += a[5];
            if (s[4] > 0) sqlLostMatchedTotal += s[4];
            if (s[5] > 0) sqlLostAlteredTotal += s[5];
            if (a[1] > 0) aeroAltTotal += a[1];
            if (a[2] > 0) aeroMissTotal += a[2];
            if (s[1] > 0) sqlAltTotal += s[1];
            if (s[2] > 0) sqlMissTotal += s[2];
            double aeroFrac = a[0] < 0 ? 0.0 : ((double)a[0] / ORIGINAL_ROWS);
            double sqlFrac = s[0] < 0 ? 0.0 : ((double)s[0] / ORIGINAL_ROWS);
            aeroFracs.add(aeroFrac); sqlFracs.add(sqlFrac);
            if (a[0] >= 0 && s[0] >= 0 && a[0] < s[0]) aeroFewer.add(i);
            if (aeroEmpty && s[0] > 0) aeroEmptySqlFound.add(i);
            Files.deleteIfExists(aeroOut); Files.deleteIfExists(sqlOut); Files.deleteIfExists(damaged);
            System.out.println("CASE seed="+seed+" idx="+i+" aeroRows="+a[0]+" aeroAlt="+a[1]+" aeroMiss="+a[2]+" aeroLost="+a[3]+" aeroLostMatched="+a[4]+" aeroLostAltered="+a[5]+" aeroEmpty="+aeroEmpty+" sqlRows="+s[0]+" sqlAlt="+s[1]+" sqlMiss="+s[2]+" sqlLost="+s[3]+" sqlLostMatched="+s[4]+" sqlLostAltered="+s[5]+" sqlStatus="+sqlStatus);
        }
        Collections.sort(aeroFracs); List<Double> sqlFracsSorted = new ArrayList<>(sqlFracs); Collections.sort(sqlFracsSorted);
        System.out.println("SUMMARY seed="+seed+" cases="+cases
            + " aeroMedian="+pct(aeroFracs,0.5)+" aeroP10="+pct(aeroFracs,0.1)+" aeroP90="+pct(aeroFracs,0.9)
            + " sqlMedian="+pct(sqlFracsSorted,0.5)+" sqlP10="+pct(sqlFracsSorted,0.1)+" sqlP90="+pct(sqlFracsSorted,0.9)
            + " aeroFewerCount="+aeroFewer.size()+" aeroEmptySqlFoundCount="+aeroEmptySqlFound.size()
            + " aeroLostMatched="+aeroLostMatchedTotal+" aeroLostAltered="+aeroLostAlteredTotal
            + " sqlLostMatched="+sqlLostMatchedTotal+" sqlLostAltered="+sqlLostAlteredTotal
            + " aeroAlt="+aeroAltTotal+" aeroMiss="+aeroMissTotal+" sqlAlt="+sqlAltTotal+" sqlMiss="+sqlMissTotal);
        System.out.println("AERO_FEWER_INDICES seed="+seed+" "+aeroFewer);
        System.out.println("AERO_EMPTY_SQL_FOUND_INDICES seed="+seed+" "+aeroEmptySqlFound);
    }
}
