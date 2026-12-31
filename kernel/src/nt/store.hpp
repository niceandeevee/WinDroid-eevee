// Microsoft's Store, whose servers have nothing for this Windows any more. When the user opens it, the app shows its own page
// over it (StoreActivity.kt): the kernel says `store` to the app. Windows starts its Store as ever and knows nothing of that.
#pragma once
#include "../ke.hpp"

namespace pn {

// Whether the Store has just come to the front with this job. Under the lock of the objects (ke::Guard); with none, store_opened().
// To be asked whenever the job gets another share of the processor, or a process.
bool store_comes(ke::Job* job);
void store_opened();

}  // namespace pn
