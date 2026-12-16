package app.zdes.data;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;

/** Вычисление признаков и поиск на телефоне. Один алгоритм для каталога и Android.
 * Формат 1: две координаты в 1/1000 длинной стороны и 128 бит сравнений яркости.
 * Точки ищутся в четырёх масштабах, без распознавания лиц или текста.
 */
public final class PlaqueVision {
    private static final int MAX = 480;
    private static final int[] PAIRS = new int[128 * 4];
    static {
        Random r = new Random(734084);
        for (int i = 0; i < PAIRS.length; i++) PAIRS[i] = r.nextInt(31) - 15;
    }

    private static class Corner {
        final int x, y, score;
        Corner(int x, int y, int score) { this.x = x; this.y = y; this.score = score; }
    }

    public static byte[] describe(byte[] gray, int width, int height) {
        if (width < 40 || height < 40 || (long)width * height != gray.length)
            return new byte[0];
        ByteBuffer out = ByteBuffer.allocate(MAX * 20);
        for (int size : new int[]{512, 384, 288, 216}) {
            double scale = (double)Math.max(width, height) / size;
            int w = (int)Math.round(width / scale), h = (int)Math.round(height / scale);
            if (Math.min(w, h) < 42) continue;
            // Усреднение по ячейкам при уменьшении и фильтр 3x3.
            int[] sum = new int[w*h], count = new int[w*h], image = new int[w*h];
            for (int y=0; y<height; y++) {
                int row = (y*h/height)*w;
                for (int x=0; x<width; x++) {
                    int pos = row+x*w/width;
                    sum[pos] += gray[y*width+x] & 255;
                    count[pos]++;
                }
            }
            for (int i=0; i<sum.length; i++)
                sum[i] = count[i]==0 ? gray[(i/w*height/h)*width+(i%w)*width/w] & 255 : sum[i]/count[i];
            for (int i=w+1; i<sum.length-w-1; i++) {
                for (int j=i-w; j<=i+w; j+=w) image[i]+=sum[j-1]+sum[j]+sum[j+1];
                image[i]/=9;
            }
            // Оценка угла по градиентам в двух направлениях.
            ArrayList<Corner> corners = new ArrayList<>();
            for (int y=17; y<h-17; y++) for (int x=17; x<w-17; x++) {
                int xx=0, yy=0, xy=0;
                for (int j=-1; j<=1; j++) for (int k=-1; k<=1; k++) {
                    int p=(y+j)*w+x+k, dx=image[p+1]-image[p-1], dy=image[p+w]-image[p-w];
                    xx+=dx*dx; yy+=dy*dy; xy+=dx*dy;
                }
                int score=(int)(((long)xx*yy-(long)xy*xy)/(xx+yy+1));
                if (score>140) corners.add(new Corner(x,y,score));
            }
            corners.sort(Comparator.comparingInt((Corner c)->c.score).reversed());
            boolean[] used = new boolean[w*h];
            int taken=0;
            for (Corner c:corners) {
                if (used[c.y*w+c.x]) continue;
                for (int y=c.y-7; y<=c.y+7; y++)
                    Arrays.fill(used, y*w+c.x-7, y*w+c.x+8, true);
                out.putShort((short)(1000*c.x/size)).putShort((short)(1000*c.y/size));
                for (int i=0; i<PAIRS.length; i+=32) {
                    int bits=0;
                    for (int j=i; j<i+32; j+=4) {
                        int a=(c.y+PAIRS[j])*w+c.x+PAIRS[j+1];
                        int b=(c.y+PAIRS[j+2])*w+c.x+PAIRS[j+3];
                        bits=(bits<<1) | (image[a]<image[b]?1:0);
                    }
                    out.put((byte)bits);
                }
                if (++taken==MAX/4) break;
            }
        }
        return Arrays.copyOf(out.array(),out.position());
    }

    /** Число пространственно согласованных пар. Для одной точки допускается одна пара. */
    public static int score(byte[] sample, byte[] reference) {
        if (!valid(sample) || !valid(reference)) return 0;
        ByteBuffer a=ByteBuffer.wrap(sample), b=ByteBuffer.wrap(reference);
        int[] x=new int[MAX], y=new int[MAX], u=new int[MAX], v=new int[MAX];
        boolean[] seen = new boolean[MAX];
        int n=0;
        for (int i=0; i<sample.length; i+=20) {
            int first=129, second=129, pos=0;
            long lo=a.getLong(i+4), hi=a.getLong(i+12);
            for (int j=0; j<reference.length; j+=20) {
                int d=Long.bitCount(lo^b.getLong(j+4))+Long.bitCount(hi^b.getLong(j+12));
                if (d<first) {second=first; first=d; pos=j;}
                else if (d<second) second=d;
            }
            if (first>32 || first*100>=second*78 || seen[pos/20]) continue;
            seen[pos/20]=true;
            x[n]=a.getShort(i); y[n]=a.getShort(i+2);
            u[n]=b.getShort(pos); v[n]=b.getShort(pos+2);
            n++;
        }
        // Каждая разнесённая пара определяет перенос, масштаб и поворот.
        // Одинаковые буквы без общего преобразования не дают достаточно голосов.
        int best=0;
        for(int p=0; p<n; p++) for(int q=p+1; q<n; q++) {
            double dx=x[q]-x[p], dy=y[q]-y[p], du=u[q]-u[p], dv=v[q]-v[p];
            double len=dx*dx+dy*dy;
            if (len<10000 || du*du+dv*dv<10000) continue;
            double cos=(du*dx+dv*dy)/len, sin=(dv*dx-du*dy)/len;
            if (cos<0.38 || cos>2.7 || Math.abs(sin)>0.55*cos) continue;
            int votes=0;
            for(int k=0; k<n; k++) {
                double ex=u[k]-u[p]-cos*(x[k]-x[p])+sin*(y[k]-y[p]);
                double ey=v[k]-v[p]-sin*(x[k]-x[p])-cos*(y[k]-y[p]);
                if(ex*ex+ey*ey<=24*24) votes++;
            }
            best=Math.max(best,votes);
            if (best>=80) return best;
        }
        return best;
    }

    public static boolean valid(byte[] data) {
        if (data.length<20*8 || data.length>20*MAX || data.length%20!=0) return false;
        ByteBuffer buf=ByteBuffer.wrap(data);
        for(int i=0; i<data.length; i+=20) for(int j=i; j<=i+2; j+=2)
            if(buf.getShort(j)<0 || buf.getShort(j)>1000) return false;
        return true;
    }

    // Близость сама по себе никогда не открывает карточку.
    public static boolean confident(int best, int runnerUp) {
        return best>=8 && best>=runnerUp*2+2;
    }
}
