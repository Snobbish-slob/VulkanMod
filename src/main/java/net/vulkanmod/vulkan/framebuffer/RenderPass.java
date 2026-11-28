package net.vulkanmod.vulkan.framebuffer;

import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.MemoryManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Describes how attachments are loaded, stored and transitioned around a rendering scope.
 * <p>
 * Clear values and the render area are supplied per begin through {@link BeginInfo}, so one
 * instance can be reused for every pass with the same attachment formats and load/store ops.
 */
public class RenderPass {
    Framebuffer framebuffer;
    long id;

    final int attachmentCount;
    AttachmentInfo colorAttachmentInfo;
    AttachmentInfo depthAttachmentInfo;

    public RenderPass(Framebuffer framebuffer, AttachmentInfo colorAttachmentInfo, AttachmentInfo depthAttachmentInfo) {
        this.framebuffer = framebuffer;
        this.colorAttachmentInfo = colorAttachmentInfo;
        this.depthAttachmentInfo = depthAttachmentInfo;

        int count = 0;
        if (colorAttachmentInfo != null)
            count++;
        if (depthAttachmentInfo != null)
            count++;

        this.attachmentCount = count;

        if (!Vulkan.DYNAMIC_RENDERING) {
            createRenderPass();
        }

    }

    public RenderPass(AttachmentInfo colorAttachmentInfo, AttachmentInfo depthAttachmentInfo) {
        this(null, colorAttachmentInfo, depthAttachmentInfo);
    }

    private void createRenderPass() {

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(attachmentCount, stack);
            VkAttachmentReference.Buffer attachmentRefs = VkAttachmentReference.calloc(attachmentCount, stack);

            VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
            subpass.pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS);

            int i = 0;

            // Color attachment
            if (colorAttachmentInfo != null) {
                VkAttachmentDescription colorAttachment = attachments.get(i);
                colorAttachment.format(colorAttachmentInfo.format)
                               .samples(VK_SAMPLE_COUNT_1_BIT)
                               .loadOp(colorAttachmentInfo.loadOp)
                               .storeOp(colorAttachmentInfo.storeOp)
                               .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                               .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                               .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                               .finalLayout(colorAttachmentInfo.finalLayout);

                VkAttachmentReference colorAttachmentRef = attachmentRefs.get(i)
                                                                         .attachment(i)
                                                                         .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);

                subpass.colorAttachmentCount(1);
                subpass.pColorAttachments(VkAttachmentReference.calloc(1, stack).put(0, colorAttachmentRef));

                ++i;
            }

            // Depth-Stencil attachment
            if (depthAttachmentInfo != null) {
                VkAttachmentDescription depthAttachment = attachments.get(i);
                depthAttachment.format(depthAttachmentInfo.format)
                               .samples(VK_SAMPLE_COUNT_1_BIT)
                               .loadOp(depthAttachmentInfo.loadOp)
                               .storeOp(depthAttachmentInfo.storeOp)
                               .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                               .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                               .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                               .finalLayout(depthAttachmentInfo.finalLayout);

                VkAttachmentReference depthAttachmentRef = attachmentRefs.get(i)
                                                                         .attachment(i)
                                                                         .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

                subpass.pDepthStencilAttachment(depthAttachmentRef);
            }

            VkRenderPassCreateInfo renderPassInfo = VkRenderPassCreateInfo.calloc(stack);
            renderPassInfo.sType$Default()
                          .pAttachments(attachments)
                          .pSubpasses(subpass);

            //Layout transition subpass depency
            int finalLayout = colorAttachmentInfo != null ? colorAttachmentInfo.finalLayout : 0;
            switch (finalLayout) {
                case VK_IMAGE_LAYOUT_PRESENT_SRC_KHR -> {
                    VkSubpassDependency.Buffer subpassDependencies = VkSubpassDependency.calloc(1, stack);
                    subpassDependencies.get(0)
                                       .srcSubpass(VK_SUBPASS_EXTERNAL)
                                       .dstSubpass(0)
                                       .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                                       .dstStageMask(VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT)
                                       .srcAccessMask(0)
                                       .dstAccessMask(0);

                    renderPassInfo.pDependencies(subpassDependencies);
                }
                case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> {
                    VkSubpassDependency.Buffer subpassDependencies = VkSubpassDependency.calloc(1, stack);
                    subpassDependencies.get(0)
                                       .srcSubpass(0)
                                       .dstSubpass(VK_SUBPASS_EXTERNAL)
                                       .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
                                       .dstStageMask(VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT)
                                       .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
                                       .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);

                    renderPassInfo.pDependencies(subpassDependencies);
                }
                default -> {
                }
            }

            LongBuffer pRenderPass = stack.mallocLong(1);

            if (vkCreateRenderPass(Vulkan.getVkDevice(), renderPassInfo, null, pRenderPass) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create render pass");
            }

            id = pRenderPass.get(0);
        }
    }

    private void transitionToAttachmentLayouts(MemoryStack stack, VkCommandBuffer commandBuffer) {
        if (colorAttachmentInfo != null
            && framebuffer.getColorAttachment().getCurrentLayout() != VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
        {
            framebuffer.getColorAttachment()
                       .transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        }
        if (depthAttachmentInfo != null
            && framebuffer.getDepthAttachment().getCurrentLayout() != VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
        {
            framebuffer.getDepthAttachment()
                       .transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        }
    }

    // Legacy render pass objects bake the load ops in, so the resume flag can't be honoured there.
    public void beginRenderPass(VkCommandBuffer commandBuffer, long framebufferId, MemoryStack stack, BeginInfo beginInfo) {
        transitionToAttachmentLayouts(stack, commandBuffer);

        VkRenderPassBeginInfo renderPassInfo = VkRenderPassBeginInfo.calloc(stack);
        renderPassInfo.sType$Default();
        renderPassInfo.renderPass(this.id);
        renderPassInfo.framebuffer(framebufferId);

        VkRect2D renderArea = VkRect2D.malloc(stack);
        renderArea.offset().set(beginInfo.x, beginInfo.y);
        renderArea.extent().set(beginInfo.width, beginInfo.height);
        renderPassInfo.renderArea(renderArea);

        VkClearValue.Buffer clearValues = VkClearValue.malloc(2, stack);
        clearValues.get(0).color().float32(0, beginInfo.clearR).float32(1, beginInfo.clearG).float32(2, beginInfo.clearB).float32(3, beginInfo.clearA);
        clearValues.get(1).depthStencil().set(beginInfo.clearDepth, 0);

        renderPassInfo.pClearValues(clearValues);

        vkCmdBeginRenderPass(commandBuffer, renderPassInfo, VK_SUBPASS_CONTENTS_INLINE);

        Renderer.getInstance().setBoundRenderPass(this);
    }

    public void endRenderPass(VkCommandBuffer commandBuffer) {
        if (Vulkan.DYNAMIC_RENDERING) {
            KHRDynamicRendering.vkCmdEndRenderingKHR(commandBuffer);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                if (colorAttachmentInfo != null
                    && framebuffer.getColorAttachment().getCurrentLayout() != this.colorAttachmentInfo.finalLayout)
                {
                    framebuffer.getColorAttachment()
                               .transitionImageLayout(stack, commandBuffer, this.colorAttachmentInfo.finalLayout);
                }
                if (depthAttachmentInfo != null
                    && framebuffer.getDepthAttachment().getCurrentLayout() != this.depthAttachmentInfo.finalLayout)
                {
                    framebuffer.getDepthAttachment()
                               .transitionImageLayout(stack, commandBuffer, this.depthAttachmentInfo.finalLayout);
                }
            }

            // Attachments in a fixed layout get no transition, so one barrier orders this pass's
            // attachment writes and shader reads before everything recorded after it
            boolean fixedColor = colorAttachmentInfo != null && framebuffer.getColorAttachment().hasFixedLayout();
            boolean fixedDepth = depthAttachmentInfo != null && framebuffer.getDepthAttachment().hasFixedLayout();
            if (fixedColor || fixedDepth) {
                Renderer.memoryBarrier(commandBuffer);
            }

        }
        else {
            vkCmdEndRenderPass(commandBuffer);

            if (colorAttachmentInfo != null)
                framebuffer.getColorAttachment().setCurrentLayout(colorAttachmentInfo.finalLayout);

            if (depthAttachmentInfo != null)
                framebuffer.getDepthAttachment().setCurrentLayout(depthAttachmentInfo.finalLayout);
        }

        Renderer.getInstance().setBoundRenderPass(null);
    }

    public void beginDynamicRendering(VkCommandBuffer commandBuffer, MemoryStack stack, BeginInfo beginInfo) {
        transitionToAttachmentLayouts(stack, commandBuffer);

        VkRect2D renderArea = VkRect2D.malloc(stack);
        renderArea.offset().set(beginInfo.x, beginInfo.y);
        renderArea.extent().set(beginInfo.width, beginInfo.height);

        VkClearValue.Buffer clearValues = VkClearValue.malloc(2, stack);
        clearValues.get(0).color().float32(0, beginInfo.clearR).float32(1, beginInfo.clearG).float32(2, beginInfo.clearB).float32(3, beginInfo.clearA);
        clearValues.get(1).depthStencil().set(beginInfo.clearDepth, 0);

        VkRenderingInfo renderingInfo = VkRenderingInfo.calloc(stack);
        renderingInfo.sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_INFO_KHR);
        renderingInfo.renderArea(renderArea);
        renderingInfo.layerCount(1);

        // Color attachment
        if (colorAttachmentInfo != null) {
            VkRenderingAttachmentInfo.Buffer colorAttachment = VkRenderingAttachmentInfo.calloc(1, stack);
            colorAttachment.sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO_KHR);
            colorAttachment.imageView(framebuffer.getColorAttachmentView());
            colorAttachment.imageLayout(framebuffer.getColorAttachment().hasFixedLayout()
                                        ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            colorAttachment.loadOp(beginInfo.resume ? VK_ATTACHMENT_LOAD_OP_LOAD : colorAttachmentInfo.loadOp);
            colorAttachment.storeOp(colorAttachmentInfo.storeOp);
            colorAttachment.clearValue(clearValues.get(0));

            renderingInfo.pColorAttachments(colorAttachment);
        }

        // Depth attachment
        if (depthAttachmentInfo != null) {
            VkRenderingAttachmentInfo depthAttachment = VkRenderingAttachmentInfo.calloc(stack);
            depthAttachment.sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO_KHR);
            depthAttachment.imageView(framebuffer.getDepthImageView());
            depthAttachment.imageLayout(framebuffer.getDepthAttachment().hasFixedLayout()
                                        ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            depthAttachment.loadOp(beginInfo.resume ? VK_ATTACHMENT_LOAD_OP_LOAD : depthAttachmentInfo.loadOp);
            depthAttachment.storeOp(depthAttachmentInfo.storeOp);
            depthAttachment.clearValue(clearValues.get(1));

            renderingInfo.pDepthAttachment(depthAttachment);
        }

        KHRDynamicRendering.vkCmdBeginRenderingKHR(commandBuffer, renderingInfo);

        Renderer.getInstance().setBoundRenderPass(this);
    }

    public Framebuffer getFramebuffer() {
        return framebuffer;
    }

    public void setFramebuffer(Framebuffer framebuffer) {
        this.framebuffer = framebuffer;
    }

    public int getColorFormat() {
        return this.colorAttachmentInfo != null ? this.colorAttachmentInfo.format : VK_FORMAT_UNDEFINED;
    }

    public int getDepthFormat() {
        return this.depthAttachmentInfo != null ? this.depthAttachmentInfo.format : VK_FORMAT_UNDEFINED;
    }

    public boolean hasColorAttachment() {
        return this.colorAttachmentInfo != null;
    }

    public boolean hasDepthAttachment() {
        return this.depthAttachmentInfo != null;
    }

    public void cleanUp() {
        if (!Vulkan.DYNAMIC_RENDERING) {
            MemoryManager.getInstance()
                         .addFrameOp(
                                 () -> vkDestroyRenderPass(Vulkan.getVkDevice(), this.id, null));
        }
    }

    public long getId() {
        return id;
    }

    /**
     * Per-begin parameters: render area, clear values and whether the pass resumes previous contents
     * (used when a command buffer has to be flushed in the middle of a pass).
     */
    public static class BeginInfo {
        public int x, y, width, height;
        public float clearR, clearG, clearB, clearA;
        public float clearDepth = 0.0f;
        public boolean resume;

        public BeginInfo setArea(int x, int y, int width, int height) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            return this;
        }

        public BeginInfo setClearColor(float r, float g, float b, float a) {
            this.clearR = r;
            this.clearG = g;
            this.clearB = b;
            this.clearA = a;
            return this;
        }

        public BeginInfo setClearDepth(float depth) {
            this.clearDepth = depth;
            return this;
        }

        public BeginInfo setResume(boolean resume) {
            this.resume = resume;
            return this;
        }
    }

    public static class AttachmentInfo {
        final Type type;
        final int format;
        int finalLayout;
        int loadOp;
        int storeOp;

        public AttachmentInfo(Type type, int format) {
            this.type = type;
            this.format = format;
            this.finalLayout = type.defaultLayout;

            this.loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
            this.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        }

        public AttachmentInfo setOps(int loadOp, int storeOp) {
            this.loadOp = loadOp;
            this.storeOp = storeOp;

            return this;
        }

        public AttachmentInfo setLoadOp(int loadOp) {
            this.loadOp = loadOp;

            return this;
        }

        public AttachmentInfo setFinalLayout(int finalLayout) {
            this.finalLayout = finalLayout;

            return this;
        }

        public int getFormat() {
            return format;
        }

        public enum Type {
            COLOR(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL),
            DEPTH(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);

            final int defaultLayout;

            Type(int layout) {
                defaultLayout = layout;
            }
        }
    }

    public static Builder builder(Framebuffer framebuffer) {
        return new Builder(framebuffer);
    }

    public static class Builder {
        Framebuffer framebuffer;
        AttachmentInfo colorAttachmentInfo;
        AttachmentInfo depthAttachmentInfo;

        public Builder(Framebuffer framebuffer) {
            this.framebuffer = framebuffer;

            if (framebuffer.hasColorAttachment)
                colorAttachmentInfo = new AttachmentInfo(AttachmentInfo.Type.COLOR, framebuffer.format).setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE);
            if (framebuffer.hasDepthAttachment)
                depthAttachmentInfo = new AttachmentInfo(AttachmentInfo.Type.DEPTH, framebuffer.depthFormat).setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_DONT_CARE);
        }

        public RenderPass build() {
            return new RenderPass(framebuffer, colorAttachmentInfo, depthAttachmentInfo);
        }

        public Builder setLoadOp(int loadOp) {
            if (colorAttachmentInfo != null) {
                colorAttachmentInfo.setLoadOp(loadOp);
            }
            if (depthAttachmentInfo != null) {
                depthAttachmentInfo.setLoadOp(loadOp);
            }


            return this;
        }

        public AttachmentInfo getColorAttachmentInfo() {
            return colorAttachmentInfo;
        }

        public AttachmentInfo getDepthAttachmentInfo() {
            return depthAttachmentInfo;
        }
    }
}
