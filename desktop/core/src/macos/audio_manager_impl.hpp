/*
   Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.
*/

#ifndef AUDIO_MANAGER_IMPL_MACOS_HPP
#define AUDIO_MANAGER_IMPL_MACOS_HPP

#ifdef __APPLE__

#include <string>

namespace detail {

/**
 * macOS backend state shared by the audio_manager core. There is no apartment/COM setup on
 * macOS; the class exists so audio_manager can keep the same `detail::audio_manager_impl` base
 * on every platform.
 */
class audio_manager_impl {
public:
    audio_manager_impl();
    ~audio_manager_impl();
};

} // namespace detail

#endif // __APPLE__
#endif // !AUDIO_MANAGER_IMPL_MACOS_HPP
