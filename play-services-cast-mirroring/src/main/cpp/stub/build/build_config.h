// SPDX-FileCopyrightText: 2026 microG Project Team
// SPDX-License-Identifier: Apache-2.0
//
// Stands in for Chromium's //build/build_config.h, which a checkout of Open Screen without its GN toolchain lacks.
#pragma once

#define BUILDFLAG(flag) (BUILDFLAG_INTERNAL_##flag())
#define BUILDFLAG_INTERNAL_IS_POSIX() (1)
#define BUILDFLAG_INTERNAL_IS_WIN() (0)
#define BUILDFLAG_INTERNAL_IS_APPLE() (0)
#define BUILDFLAG_INTERNAL_IS_MAC() (0)
#define BUILDFLAG_INTERNAL_IS_IOS() (0)
#define BUILDFLAG_INTERNAL_IS_CHROMEOS() (0)
#if defined(__ANDROID__)
#define BUILDFLAG_INTERNAL_IS_ANDROID() (1)
#define BUILDFLAG_INTERNAL_IS_LINUX() (0)
#else
#define BUILDFLAG_INTERNAL_IS_ANDROID() (0)
#define BUILDFLAG_INTERNAL_IS_LINUX() (1)
#endif
