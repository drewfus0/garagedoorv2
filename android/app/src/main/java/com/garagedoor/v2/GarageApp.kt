package com.garagedoor.v2

import android.app.Application
import com.garagedoor.v2.auth.AuthRepository
import com.garagedoor.v2.data.FirebaseDataSource
import com.garagedoor.v2.data.GarageRepository
import com.garagedoor.v2.data.PrefsDoorUiCache
import com.garagedoor.v2.data.PrefsSecretStore
import com.garagedoor.v2.local.LocalApiClient
import com.garagedoor.v2.local.NsdDiscoveryManager

class GarageApp : Application() {
    lateinit var nsdDiscovery: NsdDiscoveryManager
        private set
    lateinit var authRepository: AuthRepository
        private set
    lateinit var firebaseDataSource: FirebaseDataSource
        private set
    lateinit var garageRepository: GarageRepository
        private set

    override fun onCreate() {
        super.onCreate()
        nsdDiscovery = NsdDiscoveryManager(this)
        authRepository = AuthRepository()
        firebaseDataSource = FirebaseDataSource()
        garageRepository = GarageRepository(
            localApi = LocalApiClient(),
            cloudApi = firebaseDataSource,
            discoveredLanFlow = nsdDiscovery.discovered,
            secretStore = PrefsSecretStore(this),
            uiCache = PrefsDoorUiCache(this)
        )
    }
}
