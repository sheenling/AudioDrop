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

#ifndef RENDER_MANAGER_IMPL_MACOS_HPP
#define RENDER_MANAGER_IMPL_MACOS_HPP

#ifdef __APPLE__

#include <memory>

class render_manager;

namespace detail {

std::shared_ptr<render_manager> create_render_manager();

} // namespace detail

#endif // __APPLE__
#endif // !RENDER_MANAGER_IMPL_MACOS_HPP
