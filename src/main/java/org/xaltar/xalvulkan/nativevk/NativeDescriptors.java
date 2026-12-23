package org.xaltar.xalvulkan.nativevk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.LongBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Descripteurs natifs (Phase 1) : layout de set (bindings), pool dimensionné depuis les
 * bindings, allocation de sets. Les écritures de ressources vivent dans
 * {@link NativeResources} / le futur encodage natif.
 */
public final class NativeDescriptors {
    private NativeDescriptors() {
    }

    /** Déclaration d'un binding de set (type Vulkan + étages). */
    public record Binding(int binding, int descriptorType, int stageFlags) {
    }

    /** Tailles du pool : type de descripteur → nombre d'entrées pour {@code maxSets} sets. */
    public static Map<Integer, Integer> poolSizes(List<Binding> bindings, int maxSets) {
        Map<Integer, Integer> sizes = new LinkedHashMap<>();
        for (Binding binding : bindings) {
            sizes.merge(binding.descriptorType(), maxSets, Integer::sum);
        }
        return sizes;
    }

    /** Crée le layout de set correspondant aux bindings. */
    public static long createSetLayout(VkDevice device, List<Binding> bindings) {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer array = VkDescriptorSetLayoutBinding.calloc(bindings.size(), stack);
            for (int index = 0; index < bindings.size(); index++) {
                Binding binding = bindings.get(index);
                array.get(index)
                        .binding(binding.binding())
                        .descriptorType(binding.descriptorType())
                        .descriptorCount(1)
                        .stageFlags(binding.stageFlags());
            }
            VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                    .pBindings(array);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateDescriptorSetLayout(device, info, null, out), "vkCreateDescriptorSetLayout (natif)");
            return out.get(0);
        }
    }

    /** Crée un pool dimensionné pour {@code maxSets} sets des bindings donnés. */
    public static long createPool(VkDevice device, List<Binding> bindings, int maxSets) {
        try (MemoryStack stack = stackPush()) {
            Map<Integer, Integer> sizes = poolSizes(bindings, maxSets);
            VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(sizes.size(), stack);
            int index = 0;
            for (Map.Entry<Integer, Integer> entry : sizes.entrySet()) {
                poolSizes.get(index++).type(entry.getKey()).descriptorCount(entry.getValue());
            }
            VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                    .maxSets(maxSets)
                    .pPoolSizes(poolSizes);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateDescriptorPool(device, info, null, out), "vkCreateDescriptorPool (natif)");
            return out.get(0);
        }
    }

    /** Alloue {@code count} sets du layout donné dans le pool. */
    public static long[] allocateSets(VkDevice device, long pool, long setLayout, int count) {
        try (MemoryStack stack = stackPush()) {
            LongBuffer layouts = stack.mallocLong(count);
            for (int index = 0; index < count; index++) {
                layouts.put(index, setLayout);
            }
            VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(pool)
                    .pSetLayouts(layouts);
            LongBuffer out = stack.mallocLong(count);
            check(vkAllocateDescriptorSets(device, info, out), "vkAllocateDescriptorSets (natif)");
            long[] sets = new long[count];
            for (int index = 0; index < count; index++) {
                sets[index] = out.get(index);
            }
            return sets;
        }
    }

    /** Lie une image (vue + sampler) à un binding COMBINED_IMAGE_SAMPLER du set. */
    public static void writeImageSampler(VkDevice device, long set, int binding, long imageView, long sampler) {
        try (MemoryStack stack = stackPush()) {
            VkDescriptorImageInfo.Buffer image = VkDescriptorImageInfo.calloc(1, stack);
            image.get(0)
                    .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                    .imageView(imageView)
                    .sampler(sampler);
            VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0)
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding)
                    .descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .pImageInfo(image);
            vkUpdateDescriptorSets(device, write, null);
        }
    }

    private static void check(int result, String call) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(call + " a échoué (VkResult " + result + ")");
        }
    }
}
