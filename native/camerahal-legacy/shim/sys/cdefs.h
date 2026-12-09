#ifndef AEMU_SHIM_CDEFS_H
#define AEMU_SHIM_CDEFS_H
/* bionic's <sys/cdefs.h> macros the AOSP headers use; the toolchain's musl has none of them (only on the include path of the HAL build) */
#ifdef __cplusplus
#define __BEGIN_DECLS extern "C" {
#define __END_DECLS }
#else
#define __BEGIN_DECLS
#define __END_DECLS
#endif
#endif
