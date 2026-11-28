package net.vulkanmod.render.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.memory.buffer.StagingBuffer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.lwjgl.opengl.GL11.GL_COLOR_BUFFER_BIT;
import static org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Backend command encoder. All commands are recorded in order into the current frame's command
 * buffer, which is started lazily and submitted when the game calls {@link #submit()}.
 */
public class VkCommandEncoder implements CommandEncoderBackend {
    private static final Logger LOGGER = LogUtils.getLogger();

    private final VkGpuDevice device;
    private final Renderer renderer;
    private final VkTransientMemory transientMemory;

    private final Long2ObjectOpenHashMap<net.vulkanmod.vulkan.framebuffer.RenderPass> renderPassCache = new Long2ObjectOpenHashMap<>();

    @Nullable private VkRenderPass currentRenderPass;

    // Transfer batching: consecutive uploads share one barrier before the first copy and one
    // after the last, instead of a full barrier pair around every copy (see flushTransfers)
    private boolean transferBatchOpen;
    private final ObjectArrayList<VulkanImage> batchImages = new ObjectArrayList<>();
    private final Long2ObjectOpenHashMap<LongArrayList> batchBufferWrites = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<IntArrayList> batchImageWrites = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<LongArrayList> batchBufferReads = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<IntArrayList> batchImageReads = new Long2ObjectOpenHashMap<>();
    private final Runnable preSubmitHook = () -> {
        this.flushPendingClears();
        this.flushTransfers();
    };

    // Clears are deferred so they can become the clear of the next render pass on the texture
    private final ObjectArrayList<VkGpuTexture> pendingClears = new ObjectArrayList<>();

    // Scratch buffers shared by the render passes of this encoder (passes never overlap)
    private final ByteBuffer passPushConstants = MemoryUtil.memAlloc(VkRenderPass.MAX_PUSH_CONSTANTS);
    private final IntBuffer passDynamicOffsets = MemoryUtil.memAllocInt(VkRenderPass.MAX_DYNAMIC_OFFSETS);

    public VkCommandEncoder(VkGpuDevice device) {
        this.device = device;
        this.renderer = Renderer.getInstance();
        this.transientMemory = new VkTransientMemory(this.renderer);

        this.renderer.addPreSubmitHook(this.preSubmitHook);
    }

    private VkCommandBuffer commandBuffer() {
        this.renderer.ensureRecording();
        return Renderer.getCommandBuffer();
    }

    private void checkNotInRenderPass() {
        if (this.currentRenderPass != null) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        }
    }

    @Override
    public void submit() {
        flushTransfers();
        this.renderer.submit();
    }

    @Override
    public TransientMemory transientMemory() {
        return this.transientMemory;
    }

    // Render passes

    private net.vulkanmod.vulkan.framebuffer.RenderPass getRenderPass(int colorFormat, int depthFormat, boolean clearColor, boolean clearDepth) {
        long key = ((long) colorFormat << 34) | ((long) depthFormat << 2) | (clearColor ? 2 : 0) | (clearDepth ? 1 : 0);

        net.vulkanmod.vulkan.framebuffer.RenderPass renderPass = this.renderPassCache.get(key);
        if (renderPass == null) {
            net.vulkanmod.vulkan.framebuffer.RenderPass.AttachmentInfo colorInfo = null;
            net.vulkanmod.vulkan.framebuffer.RenderPass.AttachmentInfo depthInfo = null;

            if (colorFormat != VK_FORMAT_UNDEFINED) {
                colorInfo = new net.vulkanmod.vulkan.framebuffer.RenderPass.AttachmentInfo(net.vulkanmod.vulkan.framebuffer.RenderPass.AttachmentInfo.Type.COLOR, colorFormat)
                        .setOps(clearColor ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE)
                        .setFinalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            if (depthFormat != VK_FORMAT_UNDEFINED) {
                depthInfo = new net.vulkanmod.vulkan.framebuffer.RenderPass.AttachmentInfo(net.vulkanmod.vulkan.framebuffer.RenderPass.AttachmentInfo.Type.DEPTH, depthFormat)
                        .setOps(clearDepth ? VK_ATTACHMENT_LOAD_OP_CLEAR : VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE)
                        .setFinalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            renderPass = new net.vulkanmod.vulkan.framebuffer.RenderPass(colorInfo, depthInfo);
            this.renderPassCache.put(key, renderPass);
        }

        return renderPass;
    }

    @Override
    public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        if (this.currentRenderPass != null) {
            throw new IllegalStateException("Close the existing render pass before creating a new one!");
        }

        this.renderer.ensureRecording();

        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colorAttachments = descriptor.colorAttachments();
        if (colorAttachments.size() > 1) {
            throw new UnsupportedOperationException("VulkanMod supports a single color attachment, got " + colorAttachments.size());
        }

        RenderPassDescriptor.Attachment<Optional<Vector4fc>> colorAttachment = colorAttachments.isEmpty() ? null : colorAttachments.get(0);
        RenderPassDescriptor.Attachment<OptionalDouble> depthAttachment = descriptor.depthAttachment();

        VkTextureView colorView = colorAttachment != null ? (VkTextureView) colorAttachment.textureView() : null;
        VkTextureView depthView = depthAttachment != null ? (VkTextureView) depthAttachment.textureView() : null;

        VulkanImage colorImage = colorView != null ? colorView.getVulkanImage() : null;
        VulkanImage depthImage = depthView != null ? depthView.getVulkanImage() : null;

        VkTextureView sizeView = colorView != null ? colorView : depthView;
        int width = sizeView.getWidth(0);
        int height = sizeView.getHeight(0);

        Framebuffer framebuffer = Framebuffer.builder(colorImage, depthImage)
                                             .setAttachmentViews(colorView != null ? colorView.getImageView() : 0L,
                                                                 depthView != null ? depthView.getImageView() : 0L)
                                             .setSize(width, height)
                                             .build();

        // A deferred clear of an attachment becomes this pass's clear when the pass covers the
        // whole texture; any other deferred clear is recorded before the pass begins, since the
        // pass may sample that texture
        RenderPass.RenderArea passArea = descriptor.renderArea();
        boolean fullArea = passArea.x() == 0 && passArea.y() == 0 && passArea.width() == width && passArea.height() == height;

        Vector4f foldedClearColor = null;
        double foldedClearDepth = Double.NaN;
        if (fullArea && colorView != null) {
            foldedClearColor = colorView.texture().takePendingClearColor();
        }
        if (fullArea && depthView != null) {
            foldedClearDepth = depthView.texture().takePendingClearDepth();
        }

        flushPendingClears();

        boolean clearColor = colorAttachment != null && (colorAttachment.clearValue().isPresent() || foldedClearColor != null);
        boolean clearDepth = depthAttachment != null && (depthAttachment.clearValue().isPresent() || !Double.isNaN(foldedClearDepth));

        net.vulkanmod.vulkan.framebuffer.RenderPass renderPass = getRenderPass(
                colorImage != null ? colorImage.format : VK_FORMAT_UNDEFINED,
                depthImage != null ? depthImage.format : VK_FORMAT_UNDEFINED,
                clearColor, clearDepth);

        RenderPass.RenderArea renderArea = descriptor.renderArea();

        net.vulkanmod.vulkan.framebuffer.RenderPass.BeginInfo beginInfo = new net.vulkanmod.vulkan.framebuffer.RenderPass.BeginInfo()
                .setArea(renderArea.x(), renderArea.y(), renderArea.width(), renderArea.height());

        // A clear requested by the pass itself happens after the deferred one, so it wins
        if (clearColor) {
            Vector4fc color = colorAttachment.clearValue().isPresent() ? colorAttachment.clearValue().get() : foldedClearColor;
            beginInfo.setClearColor(color.x(), color.y(), color.z(), color.w());
        }
        if (clearDepth) {
            double depth = depthAttachment.clearValue().isPresent() ? depthAttachment.clearValue().getAsDouble() : foldedClearDepth;
            beginInfo.setClearDepth((float) depth);
        }

        flushTransfers();

        Renderer.pushDebugSection(descriptor.label().get());
        this.renderer.beginRenderPass(renderPass, framebuffer, beginInfo);

        this.currentRenderPass = new VkRenderPass(this.renderer, framebuffer, renderPass, renderArea, width, height,
                                                  depthView != null, descriptor.label(),
                                                  this.passPushConstants, this.passDynamicOffsets);
        return this.currentRenderPass;
    }

    @Override
    public void submitRenderPass() {
        if (this.currentRenderPass == null) {
            throw new IllegalStateException("Can't submit a render pass if one isn't open");
        }

        this.currentRenderPass.finish();
        this.currentRenderPass = null;

        this.renderer.endRenderPass();
        Renderer.popDebugSection();
    }

    // Clears

    private static void setClearColor(VkClearColorValue clearValue, Vector4fc color) {
        clearValue.float32(0, color.x()).float32(1, color.y()).float32(2, color.z()).float32(3, color.w());
    }

    private void clearColorImage(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image, Vector4fc clearColor) {
        beginTransfer(stack, commandBuffer);
        noteWholeImageWrite(stack, commandBuffer, image);

        VkClearColorValue clearValue = VkClearColorValue.calloc(stack);
        setClearColor(clearValue, clearColor);

        VkImageSubresourceRange.Buffer range = VkImageSubresourceRange.calloc(1, stack);
        range.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
        range.baseMipLevel(0);
        range.levelCount(VK_REMAINING_MIP_LEVELS);
        range.baseArrayLayer(0);
        range.layerCount(VK_REMAINING_ARRAY_LAYERS);

        vkCmdClearColorImage(commandBuffer, image.getId(), image.getCurrentLayout(), clearValue, range);
    }

    private void clearDepthImage(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image, double clearDepth) {
        beginTransfer(stack, commandBuffer);
        noteWholeImageWrite(stack, commandBuffer, image);

        VkClearDepthStencilValue clearValue = VkClearDepthStencilValue.calloc(stack);
        clearValue.set((float) clearDepth, 0);

        VkImageSubresourceRange.Buffer range = VkImageSubresourceRange.calloc(1, stack);
        range.aspectMask(image.aspect);
        range.baseMipLevel(0);
        range.levelCount(VK_REMAINING_MIP_LEVELS);
        range.baseArrayLayer(0);
        range.layerCount(VK_REMAINING_ARRAY_LAYERS);

        vkCmdClearDepthStencilImage(commandBuffer, image.getId(), image.getCurrentLayout(), clearValue, range);
    }

    /**
     * Only single-level textures are deferred: a render pass clear covers one mip level and
     * layer, while a texture clear covers all of them.
     */
    private static boolean canDeferClear(VkGpuTexture texture) {
        VulkanImage image = texture.getVulkanImage();
        return image.mipLevels == 1 && image.arrayLayers == 1;
    }

    private void addPendingClear(VkGpuTexture texture) {
        if (!this.pendingClears.contains(texture)) {
            this.pendingClears.add(texture);
        }
    }

    private void clearColor(VkGpuTexture texture, Vector4fc clearColor) {
        if (canDeferClear(texture)) {
            texture.setPendingClearColor(clearColor);
            addPendingClear(texture);
            return;
        }

        try (MemoryStack stack = stackPush()) {
            clearColorImage(stack, commandBuffer(), texture.getVulkanImage(), clearColor);
        }
    }

    private void clearDepth(VkGpuTexture texture, double clearDepth) {
        if (canDeferClear(texture)) {
            texture.setPendingClearDepth(clearDepth);
            addPendingClear(texture);
            return;
        }

        try (MemoryStack stack = stackPush()) {
            clearDepthImage(stack, commandBuffer(), texture.getVulkanImage(), clearDepth);
        }
    }

    /**
     * Records every deferred clear. Called before anything that could read or write a texture
     * outside a render pass that absorbs its clear: other render passes (which may sample it),
     * copies, the swapchain blit and the end of the frame.
     */
    public void flushPendingClears() {
        if (this.pendingClears.isEmpty()) {
            return;
        }

        VkCommandBuffer commandBuffer = commandBuffer();

        try (MemoryStack stack = stackPush()) {
            for (VkGpuTexture texture : this.pendingClears) {
                Vector4f color = texture.takePendingClearColor();
                double depth = texture.takePendingClearDepth();

                if (texture.isClosed()) {
                    continue;
                }

                if (color != null) {
                    clearColorImage(stack, commandBuffer, texture.getVulkanImage(), color);
                }
                if (!Double.isNaN(depth)) {
                    clearDepthImage(stack, commandBuffer, texture.getVulkanImage(), depth);
                }
            }
        }

        this.pendingClears.clear();
    }

    @Override
    public void clearColorTexture(GpuTexture colorTexture, Vector4fc clearColor) {
        checkNotInRenderPass();
        clearColor((VkGpuTexture) colorTexture, clearColor);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor, GpuTexture depthTexture, double clearDepth) {
        checkNotInRenderPass();
        clearColor((VkGpuTexture) colorTexture, clearColor);
        clearDepth((VkGpuTexture) depthTexture, clearDepth);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor, GpuTexture depthTexture, double clearDepth,
                                           int regionX, int regionY, int regionWidth, int regionHeight, int mipLevel) {
        checkNotInRenderPass();
        this.renderer.ensureRecording();
        flushPendingClears();
        flushTransfers();

        VulkanImage colorImage = ((VkGpuTexture) colorTexture).getVulkanImage();
        VulkanImage depthImage = ((VkGpuTexture) depthTexture).getVulkanImage();

        int width = colorTexture.getWidth(mipLevel);
        int height = colorTexture.getHeight(mipLevel);

        Framebuffer framebuffer = Framebuffer.builder(colorImage, depthImage)
                                             .setAttachmentViews(colorImage.getLevelImageView(mipLevel), depthImage.getLevelImageView(mipLevel))
                                             .setSize(width, height)
                                             .build();

        net.vulkanmod.vulkan.framebuffer.RenderPass renderPass = getRenderPass(colorImage.format, depthImage.format, false, false);

        net.vulkanmod.vulkan.framebuffer.RenderPass.BeginInfo beginInfo = new net.vulkanmod.vulkan.framebuffer.RenderPass.BeginInfo()
                .setArea(0, 0, width, height);

        this.renderer.beginRenderPass(renderPass, framebuffer, beginInfo);

        try (MemoryStack stack = stackPush()) {
            Renderer.clearAttachments(Renderer.getCommandBuffer(), GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT,
                                      regionX, regionY, regionWidth, regionHeight,
                                      stack.floats(clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w()), (float) clearDepth);
        }

        this.renderer.endRenderPass();
    }

    @Override
    public void clearDepthTexture(GpuTexture depthTexture, double clearDepth) {
        checkNotInRenderPass();
        clearDepth((VkGpuTexture) depthTexture, clearDepth);
    }

    // Buffer and texture transfers

    /**
     * Copies data into a staging buffer and returns the staging buffer used; the offset is
     * available through {@link StagingBuffer#getOffset()}.
     */
    private StagingBuffer stage(long size, int alignment, long srcPtr) {
        StagingBuffer stagingBuffer = Vulkan.getStagingBuffer();

        // Use a temporary staging buffer if the upload size is greater than the default one
        if (size > stagingBuffer.getBufferSize()) {
            stagingBuffer = new StagingBuffer(size);
            stagingBuffer.scheduleFree();
        }

        stagingBuffer.align(alignment);
        stagingBuffer.copyBuffer((int) size, srcPtr);

        return stagingBuffer;
    }

    /**
     * Opens the transfer batch if needed: one barrier makes everything recorded so far (draws,
     * attachment writes, earlier transfers) visible to the transfer stage. Later copies in the
     * same batch need no barrier between them unless they touch the same memory, which
     * {@link #noteBufferWrite} and {@link #noteImageWrite} check for.
     */
    private void beginTransfer(MemoryStack stack, VkCommandBuffer commandBuffer) {
        if (this.transferBatchOpen) {
            return;
        }

        VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
        barrier.sType$Default();
        barrier.srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        barrier.dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT);

        vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             0, barrier, null, null);

        this.transferBatchOpen = true;
    }

    /**
     * Orders the copies recorded so far in the batch before the ones that follow. Only needed
     * when a copy overlaps memory another copy of the same batch wrote.
     */
    private void transferToTransferBarrier(MemoryStack stack, VkCommandBuffer commandBuffer) {
        VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
        barrier.sType$Default();
        barrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
        barrier.dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT);

        vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             0, barrier, null, null);

        this.batchBufferWrites.clear();
        this.batchImageWrites.clear();
        this.batchBufferReads.clear();
        this.batchImageReads.clear();
    }

    private static boolean overlaps(long start0, long end0, long start1, long end1) {
        return start0 < end1 && start1 < end0;
    }

    private static boolean rangeOverlapsAny(Long2ObjectOpenHashMap<LongArrayList> map, long bufferId, long offset, long size) {
        LongArrayList ranges = map.get(bufferId);
        if (ranges == null) {
            return false;
        }

        for (int i = 0; i < ranges.size(); i += 2) {
            if (overlaps(offset, offset + size, ranges.getLong(i), ranges.getLong(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static void addRange(Long2ObjectOpenHashMap<LongArrayList> map, long bufferId, long offset, long size) {
        LongArrayList ranges = map.get(bufferId);
        if (ranges == null) {
            ranges = new LongArrayList();
            map.put(bufferId, ranges);
        }
        ranges.add(offset);
        ranges.add(offset + size);
    }

    /**
     * A transfer read of a range written earlier in the batch (read after write) needs the
     * earlier copies to finish first; the read is recorded so a later overlapping write
     * (write after read) also gets a barrier.
     */
    private void noteBufferRead(MemoryStack stack, VkCommandBuffer commandBuffer, long bufferId, long offset, long size) {
        if (rangeOverlapsAny(this.batchBufferWrites, bufferId, offset, size)) {
            transferToTransferBarrier(stack, commandBuffer);
        }
        addRange(this.batchBufferReads, bufferId, offset, size);
    }

    private void noteBufferWrite(MemoryStack stack, VkCommandBuffer commandBuffer, long bufferId, long offset, long size) {
        if (rangeOverlapsAny(this.batchBufferWrites, bufferId, offset, size)
            || rangeOverlapsAny(this.batchBufferReads, bufferId, offset, size)) {
            transferToTransferBarrier(stack, commandBuffer);
        }
        addRange(this.batchBufferWrites, bufferId, offset, size);
    }

    /**
     * Prepares an image region for a transfer write and leaves the image in the transfer
     * layout; it is moved back to the shader read layout when the batch is flushed.
     */
    private void noteImageWrite(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image,
                                int mipLevel, int layer, int x, int y, int width, int height) {
        if (imageRegionOverlapsAny(this.batchImageWrites, image, mipLevel, layer, x, y, width, height)
            || imageRegionOverlapsAny(this.batchImageReads, image, mipLevel, layer, x, y, width, height)) {
            transferToTransferBarrier(stack, commandBuffer);
        }
        addImageRegion(this.batchImageWrites, image, mipLevel, layer, x, y, width, height);

        if (image.getCurrentLayout() != VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
            image.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        if (!this.batchImages.contains(image)) {
            this.batchImages.add(image);
        }
    }

    private static final int WHOLE_IMAGE = -1;
    private static final int WHOLE_EXTENT = 1 << 20;

    /**
     * Whether a region overlaps one written earlier in the batch; mip level or layer
     * {@link #WHOLE_IMAGE} matches every level or layer.
     */
    private static boolean imageRegionOverlapsAny(Long2ObjectOpenHashMap<IntArrayList> map, VulkanImage image,
                                                  int mipLevel, int layer, int x, int y, int width, int height) {
        IntArrayList rects = map.get(image.getId());
        if (rects == null) {
            return false;
        }

        for (int i = 0; i < rects.size(); i += 6) {
            int rectMip = rects.getInt(i);
            int rectLayer = rects.getInt(i + 1);

            if ((rectMip == mipLevel || rectMip == WHOLE_IMAGE || mipLevel == WHOLE_IMAGE)
                && (rectLayer == layer || rectLayer == WHOLE_IMAGE || layer == WHOLE_IMAGE)
                && overlaps(x, x + width, rects.getInt(i + 2), rects.getInt(i + 2) + rects.getInt(i + 4))
                && overlaps(y, y + height, rects.getInt(i + 3), rects.getInt(i + 3) + rects.getInt(i + 5))) {
                return true;
            }
        }
        return false;
    }

    private static void addImageRegion(Long2ObjectOpenHashMap<IntArrayList> map, VulkanImage image,
                                       int mipLevel, int layer, int x, int y, int width, int height) {
        IntArrayList rects = map.get(image.getId());
        if (rects == null) {
            rects = new IntArrayList();
            map.put(image.getId(), rects);
        }
        rects.add(mipLevel);
        rects.add(layer);
        rects.add(x);
        rects.add(y);
        rects.add(width);
        rects.add(height);
    }

    private void noteWholeImageWrite(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image) {
        noteImageWrite(stack, commandBuffer, image, WHOLE_IMAGE, WHOLE_IMAGE, 0, 0, WHOLE_EXTENT, WHOLE_EXTENT);
    }

    /**
     * Orders a transfer read of an image region after earlier writes to it in the same batch,
     * and records it so a later overlapping write waits for it.
     */
    private void noteImageRead(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image,
                               int mipLevel, int layer, int x, int y, int width, int height) {
        if (imageRegionOverlapsAny(this.batchImageWrites, image, mipLevel, layer, x, y, width, height)) {
            transferToTransferBarrier(stack, commandBuffer);
        }
        addImageRegion(this.batchImageReads, image, mipLevel, layer, x, y, width, height);
    }

    /**
     * Closes the transfer batch: makes the transfer writes visible to every later stage and
     * returns the written images to the shader read layout. Called before anything that could
     * consume the transferred data (render passes, clears, image copies, presenting) and
     * before the frame is submitted.
     */
    public void flushTransfers() {
        if (!this.transferBatchOpen) {
            return;
        }

        VkCommandBuffer commandBuffer = commandBuffer();

        try (MemoryStack stack = stackPush()) {
            VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
            barrier.sType$Default();
            barrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier.dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);

            // Images still in the transfer layout go back to the shader read layout in the same barrier
            VkImageMemoryBarrier.Buffer imageBarriers = VkImageMemoryBarrier.calloc(this.batchImages.size(), stack);
            int imageBarrierCount = 0;

            for (VulkanImage image : this.batchImages) {
                if (image.getCurrentLayout() != VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL) {
                    continue;
                }

                VkImageMemoryBarrier imageBarrier = imageBarriers.get(imageBarrierCount++);
                imageBarrier.sType$Default();
                imageBarrier.oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
                imageBarrier.newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                imageBarrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
                imageBarrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
                imageBarrier.image(image.getId());
                imageBarrier.subresourceRange().set(image.aspect, 0, VK_REMAINING_MIP_LEVELS, 0, VK_REMAINING_ARRAY_LAYERS);
                imageBarrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                imageBarrier.dstAccessMask(VK_ACCESS_SHADER_READ_BIT);

                image.setCurrentLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }

            imageBarriers.limit(imageBarrierCount);

            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                 0, barrier, null, imageBarrierCount > 0 ? imageBarriers : null);
        }

        this.batchImages.clear();
        this.batchBufferWrites.clear();
        this.batchImageWrites.clear();
        this.batchBufferReads.clear();
        this.batchImageReads.clear();
        this.transferBatchOpen = false;
    }

    @Override
    public void writeToBuffer(GpuBufferSlice destination, ByteBuffer data) {
        checkNotInRenderPass();
        VkCommandBuffer commandBuffer = commandBuffer();

        VkGpuBuffer buffer = (VkGpuBuffer) destination.buffer();
        int size = data.remaining();
        if (size == 0) {
            return;
        }

        StagingBuffer stagingBuffer = stage(size, 4, MemoryUtil.memAddress(data));
        long srcOffset = stagingBuffer.getOffset();

        try (MemoryStack stack = stackPush()) {
            beginTransfer(stack, commandBuffer);
            noteBufferWrite(stack, commandBuffer, buffer.getId(), destination.offset(), size);

            VkBufferCopy.Buffer copyRegion = VkBufferCopy.calloc(1, stack);
            copyRegion.size(size);
            copyRegion.srcOffset(srcOffset);
            copyRegion.dstOffset(destination.offset());

            vkCmdCopyBuffer(commandBuffer, stagingBuffer.getId(), buffer.getId(), copyRegion);
        }
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice target) {
        checkNotInRenderPass();
        VkCommandBuffer commandBuffer = commandBuffer();

        VkGpuBuffer srcBuffer = (VkGpuBuffer) source.buffer();
        VkGpuBuffer dstBuffer = (VkGpuBuffer) target.buffer();

        try (MemoryStack stack = stackPush()) {
            beginTransfer(stack, commandBuffer);
            noteBufferRead(stack, commandBuffer, srcBuffer.getId(), source.offset(), source.length());
            noteBufferWrite(stack, commandBuffer, dstBuffer.getId(), target.offset(), source.length());

            VkBufferCopy.Buffer copyRegion = VkBufferCopy.calloc(1, stack);
            copyRegion.size(source.length());
            copyRegion.srcOffset(source.offset());
            copyRegion.dstOffset(target.offset());

            vkCmdCopyBuffer(commandBuffer, srcBuffer.getId(), dstBuffer.getId(), copyRegion);
        }
    }

    private static void copyBufferToImage(MemoryStack stack, VkCommandBuffer commandBuffer, long buffer, long bufferOffset,
                                          int bufferRowLength, int bufferImageHeight, VulkanImage image,
                                          int mipLevel, int layer, int x, int y, int width, int height) {
        VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
        region.bufferOffset(bufferOffset);
        region.bufferRowLength(bufferRowLength);
        region.bufferImageHeight(bufferImageHeight);
        region.imageSubresource().aspectMask(image.aspect);
        region.imageSubresource().mipLevel(mipLevel);
        region.imageSubresource().baseArrayLayer(layer);
        region.imageSubresource().layerCount(1);
        region.imageOffset().set(x, y, 0);
        region.imageExtent().set(width, height, 1);

        vkCmdCopyBufferToImage(commandBuffer, buffer, image.getId(), image.getCurrentLayout(), region);
    }

    @Override
    public void writeToTexture(GpuTexture destination, ByteBuffer source, int mipLevel, int depthOrLayer, int destX, int destY, int width, int height) {
        checkNotInRenderPass();
        flushPendingClears();
        VkCommandBuffer commandBuffer = commandBuffer();

        VulkanImage image = ((VkGpuTexture) destination).getVulkanImage();
        int blockSize = destination.getFormat().blockSize();
        long size = (long) width * height * blockSize;
        if (size == 0) {
            return;
        }

        StagingBuffer stagingBuffer = stage(size, Math.max(4, blockSize), MemoryUtil.memAddress(source));
        long srcOffset = stagingBuffer.getOffset();

        try (MemoryStack stack = stackPush()) {
            beginTransfer(stack, commandBuffer);
            noteImageWrite(stack, commandBuffer, image, mipLevel, depthOrLayer, destX, destY, width, height);

            copyBufferToImage(stack, commandBuffer, stagingBuffer.getId(), srcOffset, width, height, image,
                              mipLevel, depthOrLayer, destX, destY, width, height);
        }
    }

    @Override
    public void copyBufferToTexture(GpuBufferSlice source, int sourceX, int sourceY, int sourceWidth, int sourceHeight,
                                    GpuTexture destination, int destinationX, int destinationY, int copyWidth, int copyHeight,
                                    int mipLevel, int arrayLayer) {
        checkNotInRenderPass();
        flushPendingClears();
        VkCommandBuffer commandBuffer = commandBuffer();

        VulkanImage image = ((VkGpuTexture) destination).getVulkanImage();
        VkGpuBuffer buffer = (VkGpuBuffer) source.buffer();
        int blockSize = destination.getFormat().blockSize();

        long bufferOffset = source.offset() + ((long) sourceY * sourceWidth + sourceX) * blockSize;

        try (MemoryStack stack = stackPush()) {
            beginTransfer(stack, commandBuffer);
            noteBufferRead(stack, commandBuffer, buffer.getId(), bufferOffset, (long) sourceWidth * sourceHeight * blockSize);
            noteImageWrite(stack, commandBuffer, image, mipLevel, arrayLayer, destinationX, destinationY, copyWidth, copyHeight);

            copyBufferToImage(stack, commandBuffer, buffer.getId(), bufferOffset, sourceWidth, sourceHeight, image,
                              mipLevel, arrayLayer, destinationX, destinationY, copyWidth, copyHeight);
        }
    }

    @Override
    public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset, Runnable callback, int mipLevel) {
        this.copyTextureToBuffer(source, destination, offset, callback, mipLevel, 0, 0, source.getWidth(mipLevel), source.getHeight(mipLevel));
    }

    @Override
    public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset, Runnable callback, int mipLevel,
                                    int x, int y, int width, int height) {
        checkNotInRenderPass();
        flushPendingClears();
        VkCommandBuffer commandBuffer = commandBuffer();
        flushTransfers();

        VulkanImage image = ((VkGpuTexture) source).getVulkanImage();
        VkGpuBuffer buffer = (VkGpuBuffer) destination;

        try (MemoryStack stack = stackPush()) {
            int prevLayout = image.getCurrentLayout();
            image.transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);

            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.bufferOffset(offset);
            region.bufferRowLength(width);
            region.bufferImageHeight(height);
            region.imageSubresource().aspectMask(image.aspect & ~VK_IMAGE_ASPECT_STENCIL_BIT);
            region.imageSubresource().mipLevel(mipLevel);
            region.imageSubresource().baseArrayLayer(0);
            region.imageSubresource().layerCount(1);
            region.imageOffset().set(x, y, 0);
            region.imageExtent().set(width, height, 1);

            vkCmdCopyImageToBuffer(commandBuffer, image.getId(), image.getCurrentLayout(), buffer.getId(), region);

            image.transitionImageLayout(stack, commandBuffer, prevLayout == VK_IMAGE_LAYOUT_UNDEFINED ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : prevLayout);

            // Make the copied data visible to the host
            VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
            barrier.sType$Default();
            barrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier.dstAccessMask(VK_ACCESS_HOST_READ_BIT | VK_ACCESS_MEMORY_READ_BIT);
            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                 0, barrier, null, null);
        }

        // The callback runs once the frame containing the copy has completed
        RenderSystem.queueFencedTask(callback);
    }

    @Override
    public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mipLevel, int destX, int destY,
                                     int sourceX, int sourceY, int width, int height) {
        checkNotInRenderPass();
        flushPendingClears();
        VkCommandBuffer commandBuffer = commandBuffer();

        VulkanImage srcImage = ((VkGpuTexture) source).getVulkanImage();
        VulkanImage dstImage = ((VkGpuTexture) destination).getVulkanImage();

        if (!srcImage.hasFixedLayout() || !dstImage.hasFixedLayout()) {
            throw new IllegalStateException("Texture copies expect backend textures in the general layout");
        }

        try (MemoryStack stack = stackPush()) {
            beginTransfer(stack, commandBuffer);
            noteImageRead(stack, commandBuffer, srcImage, mipLevel, 0, sourceX, sourceY, width, height);
            noteImageWrite(stack, commandBuffer, dstImage, mipLevel, 0, destX, destY, width, height);

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.srcSubresource().aspectMask(srcImage.aspect).mipLevel(mipLevel).baseArrayLayer(0).layerCount(1);
            region.srcOffset().set(sourceX, sourceY, 0);
            region.dstSubresource().aspectMask(dstImage.aspect).mipLevel(mipLevel).baseArrayLayer(0).layerCount(1);
            region.dstOffset().set(destX, destY, 0);
            region.extent().set(width, height, 1);

            vkCmdCopyImage(commandBuffer, srcImage.getId(), srcImage.getCurrentLayout(),
                           dstImage.getId(), dstImage.getCurrentLayout(), region);
        }
    }

    @Override
    public GpuFence createFence() {
        checkNotInRenderPass();
        return new VkFence();
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        ((VkQueryPool) pool).writeTimestamp(commandBuffer(), index);
    }

    public VkGpuDevice getDevice() {
        return this.device;
    }

    public void destroy() {
        this.renderer.removePreSubmitHook(this.preSubmitHook);
        this.transientMemory.destroy();
        MemoryUtil.memFree(this.passPushConstants);
        MemoryUtil.memFree(this.passDynamicOffsets);
    }
}
