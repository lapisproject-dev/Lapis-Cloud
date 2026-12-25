package network.lapis.cloud.server.lists

import network.lapis.cloud.server.testdb.TestDatabase

class BoundedListsTest : BoundedListsScenarios(TestDatabase.H2)
