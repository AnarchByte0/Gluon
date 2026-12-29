package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.CompressionDecoder;
import net.minecraft.network.VarInt;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Optional;

/**
 * Optional Rust {@code zlib-rs} packet decompression path for {@link CompressionDecoder}
 * with zero-copy direct {@link ByteBuf} support via Java 25 FFM.
 * Disabled by default in {@code config/gluon.properties} ({@code network_codec_enabled=false}).
 */
@Mixin(CompressionDecoder.class)
public abstract class CompressionDecoderMixin {
    @Shadow
    @Final
    public static int MAXIMUM_UNCOMPRESSED_LENGTH;

    @Shadow
    private int threshold;

    @Shadow
    private boolean validateDecompressed;

    @Inject(
            method = "decode(Lio/netty/channel/ChannelHandlerContext;Lio/netty/buffer/ByteBuf;Ljava/util/List;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void gluon$decodeZlibRs(ChannelHandlerContext ctx, ByteBuf in, List<Object> out, CallbackInfo ci) {
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        if (api == null || !runtime.config().networkCodecEnabled || in.readableBytes() == 0) {
            return;
        }
        int mark = in.readerIndex();
        ByteBuf directOut = null;
        try {
            int uncompressedLen = VarInt.read(in);
            if (uncompressedLen == 0) {
                out.add(in.readBytes(in.readableBytes()));
                ci.cancel();
                return;
            }
            if (this.validateDecompressed && (uncompressedLen < this.threshold || uncompressedLen > MAXIMUM_UNCOMPRESSED_LENGTH)) {
                in.readerIndex(mark);
                return; // Let vanilla throw DecoderException with standard message.
            }

            if (in.isDirect() && in.nioBufferCount() == 1) {
                directOut = ctx.alloc().directBuffer(uncompressedLen);
                if (directOut.isDirect() && directOut.nioBufferCount() == 1) {
                    int written = api.zlibDecompressDirect(
                            in.nioBuffer(),
                            directOut.nioBuffer(0, uncompressedLen),
                            MAXIMUM_UNCOMPRESSED_LENGTH
                    );
                    if (written == uncompressedLen) {
                        directOut.writerIndex(uncompressedLen);
                        in.skipBytes(in.readableBytes());
                        out.add(directOut);
                        directOut = null;
                        ci.cancel();
                        return;
                    }
                }
                directOut.release();
                directOut = null;
            }

            byte[] compressed = new byte[in.readableBytes()];
            in.readBytes(compressed);
            Optional<byte[]> decodedOpt = api.zlibDecompress(compressed, MAXIMUM_UNCOMPRESSED_LENGTH);
            if (decodedOpt.isEmpty()) {
                in.readerIndex(mark);
                runtime.stats().recordNetFallback();
                return;
            }
            byte[] decoded = decodedOpt.get();
            if (decoded.length != uncompressedLen) {
                in.readerIndex(mark);
                runtime.stats().recordNetFallback();
                return;
            }
            ByteBuf outBuf = ctx.alloc().buffer(decoded.length);
            outBuf.writeBytes(decoded);
            out.add(outBuf);
            ci.cancel();
        } catch (Throwable t) {
            if (directOut != null) {
                directOut.release();
            }
            in.readerIndex(mark);
            runtime.stats().recordNetFallback();
        }
    }
}
