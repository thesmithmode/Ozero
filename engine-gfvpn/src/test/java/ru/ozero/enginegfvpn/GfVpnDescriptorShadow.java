package ru.ozero.enginegfvpn;

import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.IOException;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

@Implements(ParcelFileDescriptor.class)
public class GfVpnDescriptorShadow extends ShadowParcelFileDescriptor {
    static File backing;
    static int adopted;

    @Implementation protected static ParcelFileDescriptor fromFd(int fd) throws IOException {
        if (fd < 0) throw new IOException("invalid descriptor");
        return ParcelFileDescriptor.open(backing, ParcelFileDescriptor.MODE_READ_WRITE);
    }

    @Implementation protected static ParcelFileDescriptor adoptFd(int fd) throws IOException {
        adopted = fd;
        return ParcelFileDescriptor.open(backing, ParcelFileDescriptor.MODE_READ_WRITE);
    }
}
