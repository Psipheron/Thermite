package dev.thermite.sdl;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Renumbers a shader's descriptor bindings so the ones that survive compilation are
 * contiguous from zero.
 *
 * <p>Why this exists: SDL_shadercross maps a uniform block's SPIR-V binding straight
 * to its Metal buffer index ({@code msl_buffer = binding}) but tells SDL_GPU how many
 * uniform buffers the shader has by counting the ones SPIRV-Cross kept. If a stage
 * declares three blocks and never reads the first, the MSL uses {@code buffer(1)} and
 * {@code buffer(2)} while SDL believes there are two slots and binds only 0 and 1 —
 * Metal then fails the draw with {@code missing Buffer binding at index 2}. Vanilla's
 * {@code core/block} is exactly that case: its vertex stage imports {@code fog.glsl}
 * for the functions, never reads {@code Fog}, and the block is dropped.
 *
 * <p>The same applies to textures: a stage that drops its first sampler leaves the
 * others at indices above zero.
 *
 * <p>So: find the variables the module actually references, keep their relative
 * order, and renumber them 0, 1, 2… per descriptor set. Variables nothing references
 * are left alone — SPIRV-Cross drops them anyway, so their binding numbers cannot
 * collide with a surviving one.
 *
 * <p>The pass also reports the surviving uniform blocks' names, which is the order
 * the renderer has to push them in; that is the only way a caller can know which slot
 * a block ended up in once unused ones have been dropped.
 */
public final class SpirvBindings {

    private static final int OP_KILL = 252;
    private static final int OP_TERMINATE_INVOCATION = 4416;
    private static final int OP_NAME = 5;
    private static final int OP_MEMBER_NAME = 6;
    private static final int OP_EXT_INST_IMPORT = 11;
    private static final int OP_TYPE_POINTER = 32;
    private static final int OP_VARIABLE = 59;
    private static final int OP_DECORATE = 71;
    private static final int OP_DECORATE_ID = 332;

    private static final int DECORATION_BINDING = 33;
    private static final int DECORATION_DESCRIPTOR_SET = 34;

    private static final int STORAGE_CLASS_UNIFORM_CONSTANT = 0;
    private static final int STORAGE_CLASS_UNIFORM = 2;

    /** Uniform buffers live in sets 1 and 3, samplers and textures in sets 0 and 2. */
    private static boolean isUniformBufferSet(int set) {
        return set == 1 || set == 3;
    }

    /**
     * @param spirv         the module with its surviving bindings renumbered
     * @param uniformBlocks surviving uniform block names, in binding order (index =
     *                      the slot to push)
     * @param samplers      surviving sampler names, in binding order (index = the slot
     *                      to bind)
     */
    public record Result(byte[] spirv, List<String> uniformBlocks, List<String> samplers) {}

    private SpirvBindings() {}

    /**
     * How many fragments a shader can throw away: the {@code OpKill} and
     * {@code OpTerminateInvocation} instructions in its SPIR-V.
     *
     * <p>This is the difference between a shader that discards and one that does not, asked of
     * the binary rather than of the source: {@code core/entity.fsh} writes its discard inside
     * {@code #ifdef ALPHA_CUTOUT}, so the source text contains the word whether or not the
     * define was passed, and only the compiled module knows. Zero is also a useful answer - a
     * shader with no discard at all, next to one that has it, is what shows the count can read
     * both ways.
     *
     * @param spirv a SPIR-V module
     * @return the number of kill instructions, 0 if the shader never discards
     * @throws IllegalArgumentException if the bytes are not a SPIR-V module
     */
    public static int discards(byte[] spirv) {
        if (spirv.length < 20 || (spirv.length & 3) != 0) {
            throw new IllegalArgumentException("not a SPIR-V module: " + spirv.length + " bytes");
        }
        int[] words = new int[spirv.length / 4];
        ByteBuffer buffer = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < words.length; i++) {
            words[i] = buffer.getInt();
        }
        if (words[0] != 0x07230203) {
            throw new IllegalArgumentException(
                    "bad SPIR-V magic 0x" + Integer.toHexString(words[0]));
        }
        int count = 0;
        int offset = 5;
        while (offset < words.length) {
            int wordCount = words[offset] >>> 16;
            int opcode = words[offset] & 0xFFFF;
            if (wordCount == 0 || offset + wordCount > words.length) {
                throw new IllegalArgumentException("malformed SPIR-V instruction at word " + offset);
            }
            if (opcode == OP_KILL || opcode == OP_TERMINATE_INVOCATION) {
                count++;
            }
            offset += wordCount;
        }
        return count;
    }

    /**
     * Renumbers {@code spirv}'s bindings in place, on a copy.
     *
     * @throws IllegalArgumentException if the bytes are not a SPIR-V module
     */
    public static Result compact(byte[] spirv) {
        if (spirv.length < 20 || (spirv.length & 3) != 0) {
            throw new IllegalArgumentException("not a SPIR-V module: " + spirv.length + " bytes");
        }
        int[] words = new int[spirv.length / 4];
        ByteBuffer buffer = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < words.length; i++) {
            words[i] = buffer.getInt();
        }
        if (words[0] != 0x07230203) {
            throw new IllegalArgumentException(
                    "bad SPIR-V magic 0x" + Integer.toHexString(words[0]));
        }

        Map<Integer, Integer> bindings = new HashMap<>();
        Map<Integer, Integer> sets = new HashMap<>();
        Map<Integer, Integer> storageClasses = new HashMap<>();
        Map<Integer, Integer> typeOfVariable = new HashMap<>();
        // OpTypePointer's pointee, so a variable's name can be found: the struct type
        // carries the block's name, the pointer to it does not.
        Map<Integer, Integer> pointeeOf = new HashMap<>();
        Map<Integer, String> names = new HashMap<>();
        List<int[]> instructions = new ArrayList<>();

        int offset = 5;
        while (offset < words.length) {
            int wordCount = words[offset] >>> 16;
            int opcode = words[offset] & 0xFFFF;
            if (wordCount == 0 || offset + wordCount > words.length) {
                throw new IllegalArgumentException("malformed SPIR-V instruction at word " + offset);
            }
            instructions.add(new int[] {offset, wordCount, opcode});
            switch (opcode) {
                case OP_DECORATE -> {
                    if (wordCount >= 4) {
                        int id = words[offset + 1];
                        int decoration = words[offset + 2];
                        if (decoration == DECORATION_BINDING) {
                            bindings.put(id, words[offset + 3]);
                        } else if (decoration == DECORATION_DESCRIPTOR_SET) {
                            sets.put(id, words[offset + 3]);
                        }
                    }
                }
                case OP_DECORATE_ID -> {
                    if (wordCount >= 4) {
                        int id = words[offset + 1];
                        int decoration = words[offset + 2];
                        if (decoration == DECORATION_BINDING) {
                            bindings.put(id, words[offset + 3]);
                        } else if (decoration == DECORATION_DESCRIPTOR_SET) {
                            sets.put(id, words[offset + 3]);
                        }
                    }
                }
                case OP_VARIABLE -> {
                    if (wordCount >= 4) {
                        int type = words[offset + 1];
                        int id = words[offset + 2];
                        storageClasses.put(id, words[offset + 3]);
                        typeOfVariable.put(id, type);
                    }
                }
                case OP_TYPE_POINTER -> {
                    if (wordCount >= 4) {
                        pointeeOf.put(words[offset + 1], words[offset + 3]);
                    }
                }
                case OP_NAME -> {
                    if (wordCount >= 3) {
                        names.put(words[offset + 1], literalString(words, offset + 2, wordCount - 2));
                    }
                }
                default -> {
                }
            }
            offset += wordCount;
        }

        // A variable is "referenced" when its id appears as an operand of any
        // instruction other than the ones that merely declare or describe it.
        // OpVariable is skipped because its operands include its own id, and
        // decorations/names are skipped because they do too.
        java.util.Set<Integer> referenced = new java.util.HashSet<>();
        for (int[] instruction : instructions) {
            int start = instruction[0];
            int wordCount = instruction[1];
            int opcode = instruction[2];
            if (opcode == OP_VARIABLE || opcode == OP_DECORATE || opcode == OP_DECORATE_ID
                    || opcode == OP_NAME || opcode == OP_MEMBER_NAME || opcode == OP_EXT_INST_IMPORT) {
                continue;
            }
            for (int i = start + 1; i < start + wordCount; i++) {
                if (storageClasses.containsKey(words[i])) {
                    referenced.add(words[i]);
                }
            }
        }

        // Renumber the survivors of each set, in their original binding order.
        Map<Integer, List<Integer>> bySet = new LinkedHashMap<>();
        referenced.stream()
                .filter(id -> bindings.containsKey(id) && sets.containsKey(id))
                .sorted(Comparator.comparingInt(id -> bindings.get(id)))
                .forEach(id -> bySet.computeIfAbsent(sets.get(id), s -> new ArrayList<>()).add(id));
        for (Map.Entry<Integer, List<Integer>> entry : bySet.entrySet()) {
            List<Integer> ids = entry.getValue();
            for (int slot = 0; slot < ids.size(); slot++) {
                rewriteDecoration(words, instructions, bindings, ids.get(slot),
                        DECORATION_BINDING, slot);
            }
        }

        // Report the survivors in slot order: uniform blocks and samplers.
        List<Integer> sorted = new ArrayList<>(referenced);
        sorted.sort(Comparator.comparingInt(id -> {
            Integer set = sets.get(id);
            Integer binding = bindings.get(id);
            return (set == null ? 99 : set) * 1000 + (binding == null ? 999 : binding);
        }));
        List<String> uniformBlocks = new ArrayList<>();
        List<String> samplers = new ArrayList<>();
        for (int id : sorted) {
            Integer set = sets.get(id);
            Integer storage = storageClasses.get(id);
            if (set == null || storage == null) {
                continue;
            }
            // A uniform block is named on its struct type (GLSL's `uniform Fog { … }`
            // has no instance name); a sampler is named on its variable.
            String name = names.get(id);
            if (name == null || name.isEmpty()) {
                // glslang gives an instance-less uniform block's variable an empty
                // name; the block's own name is on the struct type behind the pointer.
                Integer pointee = pointeeOf.get(typeOfVariable.get(id));
                name = names.getOrDefault(
                        pointee != null ? pointee : typeOfVariable.get(id), "unnamed");
            }
            if (isUniformBufferSet(set) && storage == STORAGE_CLASS_UNIFORM) {
                uniformBlocks.add(name);
            } else if (!isUniformBufferSet(set)
                    && storage == STORAGE_CLASS_UNIFORM_CONSTANT) {
                samplers.add(name);
            }
        }

        ByteBuffer out = ByteBuffer.allocate(words.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int word : words) {
            out.putInt(word);
        }
        return new Result(out.array(), List.copyOf(uniformBlocks), List.copyOf(samplers));
    }

    /** Rewrites the literal of one {@code OpDecorate <id> <decoration> <literal>}. */
    private static void rewriteDecoration(int[] words, List<int[]> instructions,
                                          Map<Integer, Integer> bindings,
                                          int id, int decoration, int value) {
        for (int[] instruction : instructions) {
            int start = instruction[0];
            int wordCount = instruction[1];
            int opcode = instruction[2];
            if ((opcode == OP_DECORATE || opcode == OP_DECORATE_ID)
                    && wordCount >= 4
                    && words[start + 1] == id
                    && words[start + 2] == decoration) {
                words[start + 3] = value;
                if (decoration == DECORATION_BINDING) {
                    bindings.put(id, value);
                }
                return;
            }
        }
    }

    private static String literalString(int[] words, int first, int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) {
            int word = words[first + i];
            for (int b = 0; b < 4; b++) {
                char c = (char) ((word >>> (8 * b)) & 0xFF);
                if (c == 0) {
                    return out.toString();
                }
                out.append(c);
            }
        }
        return out.toString();
    }
}
