import app.zdes.data.PlaqueVision;
import java.io.DataInputStream;
import java.io.BufferedInputStream;
import java.util.ArrayList;
import java.util.Base64;

/** Read batches of length-prefixed greyscale frames prepared by tools/offline_pack.py. */
public class ReferenceFeatures {
    public static void main(String[] args) throws Exception {
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in));
        ArrayList<byte[]> features = new ArrayList<>();
        int count = in.readInt();
        for(int i=0; i<count; i++) {
            int w=in.readInt(), h=in.readInt();
            if (w<1 || h<1 || w>1600 || h>1600) throw new IllegalArgumentException();
            byte[] gray = new byte[w*h];
            in.readFully(gray);
            byte[] desc=PlaqueVision.describe(gray,w,h);
            if (args.length==0) System.out.println(Base64.getEncoder().encodeToString(desc));
            else features.add(desc);
        }
        for(byte[] a:features) {
            for (byte[] b:features) System.out.print(PlaqueVision.score(a,b)+" ");
            System.out.println();
        }
    }
}
