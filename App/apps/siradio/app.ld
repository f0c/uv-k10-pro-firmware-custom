/* SW Radio, a paged app: the root (code, constants, data) from the start of the
 * overlay, a window at its end that holds one leaf at a time (leaf_load). */
APP_VMA       = DEFINED(APP_VMA) ? APP_VMA : 0x20000280;
APP_LENGTH    = 0x1000;
LEAF_WIN_VMA  = APP_VMA + APP_LENGTH - LEAF_WIN_SIZE;

ENTRY(app_main)

MEMORY { APP (rwx) : ORIGIN = APP_VMA, LENGTH = APP_LENGTH }

SECTIONS {
    .app APP_VMA : {
        KEEP(*(.text.entry))      /* app_main pinned to offset 0 */
        *(.text .text.*)
        *(.rodata .rodata.*)
        . = ALIGN(4);
        *(.data .data.*)
        . = ALIGN(4);
    } > APP

    .glue_7        : { *(.glue_7) } > APP
    .glue_7t       : { *(.glue_7t) } > APP
    .vfp11_veneer  : { *(.vfp11_veneer) } > APP
    .v4_bx         : { *(.v4_bx) } > APP
    .iplt          : { *(.iplt) } > APP
    .igot.plt      : { *(.igot.plt) } > APP
    .rel.dyn       : { *(.rel.dyn) *(.rel.iplt) } > APP

    .app_bss (NOLOAD) : {         /* the loader zeroes the overlay first */
        *(.bss .bss.* COMMON)
        . = ALIGN(4);
    } > APP

    __app_end = .;
    ASSERT(__app_end <= LEAF_WIN_VMA, "SW Radio root overlaps the leaf window")

    OVERLAY LEAF_WIN_VMA : NOCROSSREFS AT (APP_VMA + APP_LENGTH) {
        .leaf0 { KEEP(*(.leaf0)) . = ALIGN(4); }
        .leaf1 { KEEP(*(.leaf1)) . = ALIGN(4); }
        .leaf2 { KEEP(*(.leaf2)) . = ALIGN(4); }
        .leaf3 { KEEP(*(.leaf3)) . = ALIGN(4); }
    } > APP

    /DISCARD/ : { *(.ARM.exidx*) *(.ARM.extab*) *(.eh_frame*) *(.comment) *(.note.*) }
}
