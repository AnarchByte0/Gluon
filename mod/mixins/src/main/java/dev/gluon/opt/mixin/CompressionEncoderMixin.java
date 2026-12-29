package dev.gluon.opt.mixin;

import dev.gluon.opt.GluonRuntime;
import dev.gluon.opt.nativeapi.GluonNative;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.VarInt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Optional;

/**
 * Optional Rust {@code zlib-rs} packet compression path for {@link CompressionEncoder}
 * with zero-copy direct {@link ByteBuf} support via Java 25 FFM.
 * Disabled by default in {@code config/gluon.properties} ({@code network_codec_enabled=false}).
 */
@Mixin(CompressionEncoder.class)
public abstract class CompressionEncoderMixin {
    @Shadow
    private int threshold;

    @Inject(
            method = "encode(Lio/netty/channel/ChannelHandlerContext;Lio/netty/buffer/ByteBuf;Lio/netty/buffer/ByteBuf;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void gluon$encodeZlibRs(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out, CallbackInfo ci) {
        GluonRuntime runtime = GluonRuntime.get();
        GluonNative api = runtime.nativeApi();
        if (api == null || !runtime.config().networkCodecEnabled) {
            return;
        }
        int mark = msg.readerIndex();
        try {
            int readable = msg.readableBytes();
            if (readable < this.threshold) {
                VarInt.write(out, 0);
                out.writeBytes(msg);
                ci.cancel();
                return;
            }

            if (msg.isDirect() && msg.nioBufferCount() == 1) {
                ByteBuf tmp = ctx.alloc().directBuffer(readable + 64);
                try {
                    if (tmp.isDirect() && tmp.nioBufferCount() == 1) {
                        int written = api.zlibCompressDirect(
                                msg.nioBuffer(),
                                tmp.nioBuffer(0, tmp.writableBytes()),
                                4
                        );
                        if (written >= 0) {
                            VarInt.write(out, readable);
                            out.writeBytes(tmp, 0, written);
                            msg.skipBytes(readable);
                            ci.cancel();
                            return;
                        }
                    }
                } finally {
                    tmp.release();
                }
            }

            byte[] raw = new byte[readable];
            msg.readBytes(raw);
            Optional<byte[]> compressedOpt = api.zlibCompress(raw, 4);
            if (compressedOpt.isEmpty()) {
                msg.readerIndex(mark);
                runtime.stats().recordNetFallback();
                return;
            }
            VarInt.write(out, readable);
            out.writeBytes(compressedOpt.get());
            ci.cancel();
        } catch (Throwable t) {
            msg.readerIndex(mark);
            runtime.stats().recordNetFallback();
        }
    }
}
