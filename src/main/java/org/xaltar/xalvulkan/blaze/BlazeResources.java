package org.xaltar.xalvulkan.blaze;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuFence;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.xaltar.xalvulkan.vk.VulkanContext;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** Buffers, fences et allocation mémoire du backend Blaze3D Vulkan. */
final class BlazeResources {
    private static final org.xaltar.xallib.log.XalLog LOG =
            org.xaltar.xallib.log.XalLog.forTag("XalVulkan");
    private static int bufferCount;

    /** Pool de buffers reutilisables (meme usage + meme taille) : evite vkCreateBuffer/vkAllocateMemory/vkFreeMemory par frame. */
    private static final long POOL_MAX_BYTES = 256L * 1024 * 1024;
    private static final java.util.concurrent.atomic.AtomicLong POOL_BYTES = new java.util.concurrent.atomic.AtomicLong();
    private static final Map<Long, java.util.ArrayDeque<BlazeBuffer>> POOL = new HashMap<>();
    private static final List<BlazeBuffer> RECYCLE_PENDING = new ArrayList<>();

    private static long poolKey(int usage, long size) {
        return (size << 8) ^ usage;
    }

    static BlazeBuffer takePooled(int usage, long size) {
        long key = poolKey(usage, size);
        synchronized (POOL) {
            java.util.ArrayDeque<BlazeBuffer> deque = POOL.get(key);
            if (deque == null || deque.isEmpty()) {
                return null;
            }
            BlazeBuffer buffer = deque.pollFirst();
            POOL_BYTES.addAndGet(-buffer.size());
            buffer.revive();
            return buffer;
        }
    }

    /** Programme le retour au pool apres la fin de la frame (le GPU peut encore lire le buffer). */
    static boolean recycleLater(BlazeBuffer buffer) {
        if (buffer.size() <= 0L || buffer.size() > 4L * 1024 * 1024) {
            return false;
        }
        synchronized (RECYCLE_PENDING) {
            RECYCLE_PENDING.add(buffer);
        }
        return true;
    }

    /** Remet un buffer ferme dans le pool (appele apres le fence de la frame qui l utilisait). */
    static void recycle(BlazeBuffer buffer) {
        synchronized (POOL) {
            if (POOL_BYTES.get() + buffer.size() > POOL_MAX_BYTES) {
                buffer.destroyNow();
                return;
            }
            POOL.computeIfAbsent(poolKey(buffer.usage(), buffer.size()),
                    key -> new java.util.ArrayDeque<>()).addFirst(buffer);
            POOL_BYTES.addAndGet(buffer.size());
        }
    }

    /** Appele apres une attente GPU (cleanup) : libere ou recycle les buffers fermes. */
    static void drainRecycle() {
        List<BlazeBuffer> list;
        synchronized (RECYCLE_PENDING) {
            if (RECYCLE_PENDING.isEmpty()) {
                return;
            }
            list = new ArrayList<>(RECYCLE_PENDING);
            RECYCLE_PENDING.clear();
        }
        for (BlazeBuffer buffer : list) {
            synchronized (POOL) {
                if (POOL_BYTES.get() + buffer.size() > POOL_MAX_BYTES) {
                    buffer.destroyNow();
                    continue;
                }
                POOL.computeIfAbsent(poolKey(buffer.usage(), buffer.size()),
                        key -> new java.util.ArrayDeque<>()).addFirst(buffer);
                POOL_BYTES.addAndGet(buffer.size());
            }
        }
    }

    private BlazeResources() {
    }

    /** Perte du device logique (VK_ERROR_DEVICE_LOST) : erreur recuperable en recreant le device. */
    static final class DeviceLostException extends IllegalStateException {
        DeviceLostException(String message) {
            super(message);
        }
    }

    /** Exception appropriee pour un VkResult d'echec : DeviceLostException si le device est perdu. */
    static IllegalStateException error(int result, String call) {
        if (result == VK_ERROR_DEVICE_LOST) {
            return new DeviceLostException(call + " a échoué (VkResult " + result + ")");
        }
        return new IllegalStateException(call + " a échoué (VkResult " + result + ")");
    }

    static void check(int result, String call) {
        if (result != VK_SUCCESS) {
            throw error(result, call);
        }
    }

    static boolean isDeviceLost(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof DeviceLostException) {
                return true;
            }
        }
        return false;
    }

    private static boolean memoryTypesLogged;
    private static boolean deviceMemoryLogged;
    private static boolean deviceMemoryFallbackLogged;
    private static boolean deviceAllocationFallbackLogged;
    private static final boolean DEVICE_BUFFERS =
            flag("xalvulkan.blaze.devicebuffers", "XALVULKAN_BLAZE_DEVICEBUFFERS");

    static boolean deviceBuffersEnabled() {
        return DEVICE_BUFFERS;
    }

    private static boolean flag(String property, String env) {
        String value = System.getProperty(property);
        if (value == null) {
            value = System.getenv(env);
        }
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return !(trimmed.equalsIgnoreCase("false") || trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("no") || trimmed.equals("0"));
    }

    /**
     * Type de memoire pour un usage donne. Priorite au type "hote" exact (HOST_VISIBLE|HOST_COHERENT sans
     * DEVICE_LOCAL) comme VulkanMod : memoire systeme cachee ; sinon on tombe sur la BAR (write-combined),
     * dont les lectures CPU sont tres lentes (snapshots d'uniformes ~1 µs).
     * Si {@code preferDeviceLocal}, prefere un type DEVICE_LOCAL|HOST_VISIBLE|HOST_COHERENT (VRAM mappee
     * type BAR/ReBAR) pour les buffers de geometrie Sodium lus intensivement par le GPU.
     */
    static int memoryType(VulkanContext context, int typeBits, int flags, MemoryStack stack) {
        return memoryType(context, typeBits, flags, stack, false);
    }

    private static int memoryType(VulkanContext context, int typeBits, int flags, MemoryStack stack,
            boolean preferDeviceLocal) {
        VkPhysicalDeviceMemoryProperties properties = VkPhysicalDeviceMemoryProperties.calloc(stack);
        vkGetPhysicalDeviceMemoryProperties(context.physical(), properties);
        if (!memoryTypesLogged) {
            memoryTypesLogged = true;
            StringBuilder sb = new StringBuilder("Blaze3D Vulkan : types de memoire");
            for (int index = 0; index < properties.memoryTypeCount(); index++) {
                sb.append(" #").append(index).append("=0x")
                        .append(Integer.toHexString(properties.memoryTypes(index).propertyFlags()))
                        .append("(heap ").append(properties.memoryTypes(index).heapIndex()).append(')');
            }
            LOG.info(sb.toString());
            VkBlazeEncoder.Prof.memInfo = sb.substring("Blaze3D Vulkan : types de memoire".length()).trim();
        }
        if (preferDeviceLocal) {
            int wanted = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT | VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                    | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
            for (int index = 0; index < properties.memoryTypeCount(); index++) {
                int propertyFlags = properties.memoryTypes(index).propertyFlags();
                if ((typeBits & (1 << index)) != 0 && (propertyFlags & wanted) == wanted) {
                    if (!deviceMemoryLogged) {
                        deviceMemoryLogged = true;
                        LOG.info("Blaze3D Vulkan : buffers device-local type #" + index
                                + " flags=0x" + Integer.toHexString(propertyFlags)
                                + " heap " + properties.memoryTypes(index).heapIndex());
                    }
                    return index;
                }
            }
            if (!deviceMemoryFallbackLogged) {
                deviceMemoryFallbackLogged = true;
                LOG.info("Blaze3D Vulkan : aucun type device-local hote coherent, repli memoire hote");
            }
        }
        // 1) priorite au type hote COHERENT **et CACHE** (HOST_CACHED) : sur ce GPU le type coherent simple
        //    (#1=0x6) est non cache -> lectures/ecritures CPU tres lentes (snapshots d'uniformes ~1 µs).
        for (int index = 0; index < properties.memoryTypeCount(); index++) {
            int propertyFlags = properties.memoryTypes(index).propertyFlags();
            if ((typeBits & (1 << index)) != 0
                    && (propertyFlags & (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
                            | VK_MEMORY_PROPERTY_HOST_CACHED_BIT))
                            == (flags | VK_MEMORY_PROPERTY_HOST_CACHED_BIT)) {
                return index;
            }
        }
        for (int index = 0; index < properties.memoryTypeCount(); index++) {
            if ((typeBits & (1 << index)) != 0
                    && (properties.memoryTypes(index).propertyFlags()
                            & ~VK_MEMORY_PROPERTY_HOST_CACHED_BIT) == flags) {
                return index;
            }
        }
        for (int index = 0; index < properties.memoryTypeCount(); index++) {
            if ((typeBits & (1 << index)) != 0
                    && (properties.memoryTypes(index).propertyFlags() & flags) == flags) {
                return index;
            }
        }
        throw new IllegalStateException("aucun type de mémoire Vulkan pour " + flags);
    }

    /** Buffer hôte visible/cohérent, mappé en permanence : écriture CPU directe. */
    static final class BlazeBuffer extends GpuBuffer {
        private static final java.util.Set<BlazeBuffer> LIVE =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        long buffer;
        long memory;
        ByteBuffer view;
        private ByteBuffer copyView;
        private boolean closed;
        private final boolean preferDeviceLocal;
        /** Generation des ecritures CPU (mapBuffer/copyToBuffer/repli) : invalide les ombres par slot. */
        long cpuGeneration;
        /** Etat CPU par buffer (remplace les ensembles/maps boxees du cache d'ombres de l'encodeur). */
        boolean everMapped;
        int cpuWrittenEpoch;
        final long[] shadowGen = {-1L, -1L, -1L, -1L};
        final long[] shadowHandle = new long[4];
        final long[] shadowOffset = new long[4];
        final int[] shadowEpoch = new int[4];
        /** Nombre d'octets valides dans l'ombre (view et arene synchrones jusqu'a cette longueur). */
        final int[] shadowLength = new int[4];
        /** Capacite allouee dans l'arene pour l'ombre d'index (0 pour les autres buffers). */
        final int[] shadowCapacity = new int[4];

        /** Vue reutilisable pour les copies (thread de rendu uniquement) : evite un duplicate() par copie. */
        ByteBuffer copyView() {
            ByteBuffer value = copyView;
            if (value == null) {
                value = view.duplicate();
                copyView = value;
            }
            return value;
        }

        BlazeBuffer(VulkanContext context, int usage, long size, ByteBuffer upload) {
            this(context, usage, size, upload, false);
        }

        BlazeBuffer(VulkanContext context, int usage, long size, ByteBuffer upload, boolean preferDeviceLocal) {
            super(usage, size);
            VkBlazeEncoder.Prof.bufCreated++;
            this.preferDeviceLocal = preferDeviceLocal;
            int index = ++bufferCount;
            Blaze.step("buffer #" + index + " " + size + " octets usage " + usage);
            if (index <= 40 || index % 100 == 0) {
                LOG.info("Blaze3D Vulkan : buffer #" + index + " " + size + " octets usage " + usage
                        + (preferDeviceLocal ? " device-local" : " host"));
            }
            allocate(context, upload);
            LIVE.add(this);
        }

        /** Cree VkBuffer + memoire hote mappee (constructeur et recreation apres perte de device). */
        private void allocate(VulkanContext context, ByteBuffer upload) {
            VkDevice device = context.device();
            long bytes = Math.max(1L, size());
            try (MemoryStack stack = stackPush()) {
                VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                        .size(bytes)
                        .usage(BlazeState.bufferUsage(usage()) | VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                        .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                LongBuffer out = stack.mallocLong(1);
                check(vkCreateBuffer(device, info, null, out), "vkCreateBuffer (blaze)");
                buffer = out.get(0);
                VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
                vkGetBufferMemoryRequirements(device, buffer, requirements);
                int flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
                VkMemoryAllocateInfo allocate = VkMemoryAllocateInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                        .allocationSize(requirements.size())
                        .memoryTypeIndex(memoryType(context, requirements.memoryTypeBits(), flags, stack,
                                preferDeviceLocal));
                LongBuffer memoryOut = stack.mallocLong(1);
                int allocated = vkAllocateMemory(device, allocate, null, memoryOut);
                if (allocated != VK_SUCCESS && preferDeviceLocal) {
                    if (!deviceAllocationFallbackLogged) {
                        deviceAllocationFallbackLogged = true;
                        LOG.warn("Blaze3D Vulkan : allocation device-local impossible (VkResult "
                                + allocated + "), repli memoire hote");
                    }
                    allocate.memoryTypeIndex(memoryType(context, requirements.memoryTypeBits(), flags, stack, false));
                    allocated = vkAllocateMemory(device, allocate, null, memoryOut);
                }
                check(allocated, "vkAllocateMemory (blaze)");
                memory = memoryOut.get(0);
                check(vkBindBufferMemory(device, buffer, memory, 0), "vkBindBufferMemory (blaze)");
                PointerBuffer pointer = stack.mallocPointer(1);
                check(vkMapMemory(device, memory, 0, bytes, 0, pointer), "vkMapMemory (blaze)");
                view = MemoryUtil.memByteBuffer(pointer.get(0), (int) bytes);
                view.order(java.nio.ByteOrder.nativeOrder());
                if (upload != null) {
                    view.put(upload.duplicate());
                }
            }
        }

        /** Recree le buffer (contenu perdu) apres recreation du device logique. */
        private void recreate(VulkanContext context) {
            copyView = null;
            allocate(context, null);
        }

        /** Abandonne le buffer sans le detruire (device perdu ou buffer interne remplace). */
        void abandon() {
            closed = true;
            LIVE.remove(this);
        }
        @Override
        public boolean isClosed() {
            return closed;
        }

        void revive() {
            closed = false;
            cpuGeneration++;
        }

        void destroyNow() {
            LIVE.remove(this);
            VulkanContext context = Blaze.context();
            if (context == null) {
                return;
            }
            Blaze.forgetBuffer(buffer);
            vkUnmapMemory(context.device(), memory);
            vkDestroyBuffer(context.device(), buffer, null);
            vkFreeMemory(context.device(), memory, null);
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            VulkanContext context = Blaze.context();
            if (context == null) {
                return;
            }
            if (size() > 0L && size() <= 4L * 1024 * 1024) {
                Blaze.destroyLater(() -> recycle(this));
                return;
            }
            Blaze.destroyLater(this::destroyNow);
        }
    }

    /**
     * Jeton de "travail GPU termine" pour le jeu (recyclage des ring buffers DynamicUniforms).
     * Comme VulkanMod, reponse immediate : nos copies (snapshots d'uniformes, arene de staging) sont
     * faites a l'enregistrement, donc le jeu peut reutiliser son buffer sans attendre le GPU.
     */
    /** Recree tous les buffers vivants sur le nouveau device (contenu perdu) ; pools abandonnes. */
    static void recreateAll(VulkanContext context) {
        synchronized (RECYCLE_PENDING) {
            RECYCLE_PENDING.clear();
        }
        synchronized (POOL) {
            POOL.clear();
            POOL_BYTES.set(0L);
        }
        for (BlazeBuffer buffer : new ArrayList<>(BlazeBuffer.LIVE)) {
            if (buffer.isClosed()) {
                BlazeBuffer.LIVE.remove(buffer);
                continue;
            }
            try {
                buffer.recreate(context);
            } catch (Throwable error) {
                BlazeBuffer.LIVE.remove(buffer);
                LOG.warn("Blaze3D Vulkan : recreation buffer impossible : " + error);
            }
        }
    }
    static final class BlazeFence implements GpuFence {
        BlazeFence(VulkanContext context) {
        }

        @Override
        public void close() {
        }

        @Override
        public boolean awaitCompletion(long timeoutNanos) {
            VkBlazeEncoder.Prof.fenceN++;
            return true;
        }
    }
}
