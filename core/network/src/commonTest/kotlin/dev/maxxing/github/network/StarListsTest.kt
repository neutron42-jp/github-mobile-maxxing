package dev.maxxing.github.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StarListsTest {

    private fun createClient(engine: MockEngine): HttpClient = HttpClient(engine) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; isLenient = true })
        }
    }

    private fun repoNodeJson(id: String, fullName: String): String {
        val owner = fullName.substringBefore('/')
        val name = fullName.substringAfter('/')
        return """
            {
              "id": "$id",
              "name": "$name",
              "nameWithOwner": "$fullName",
              "description": "Repo $id",
              "isPrivate": false,
              "stargazerCount": 42,
              "forkCount": 3,
              "updatedAt": "2026-12-08T00:00:00Z",
              "viewerHasStarred": true,
              "owner": { "login": "$owner", "avatarUrl": "" },
              "primaryLanguage": null,
              "defaultBranchRef": { "name": "main" }
            }
        """.trimIndent()
    }

    @Test
    fun fetchViewerStarListsPaginatesAndParsesMetadata() = runTest {
        val requestedCursors = mutableListOf<String?>()
        val engine = MockEngine { request ->
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            val after = body["variables"]?.jsonObject?.get("after")?.jsonPrimitive?.content
            requestedCursors += after
            val content = if (after == null) {
                """
                    {
                      "data": {
                        "viewer": {
                          "lists": {
                            "pageInfo": { "hasNextPage": true, "endCursor": "list_c1" },
                            "nodes": [
                              {
                                "id": "UL_1",
                                "name": "CLI Tools",
                                "slug": "cli-tools",
                                "description": "Favorite CLI tools",
                                "isPrivate": false,
                                "items": { "totalCount": 12 }
                              }
                            ]
                          }
                        }
                      }
                    }
                """.trimIndent()
            } else {
                """
                    {
                      "data": {
                        "viewer": {
                          "lists": {
                            "pageInfo": { "hasNextPage": false, "endCursor": null },
                            "nodes": [
                              {
                                "id": "UL_2",
                                "name": "Private Picks",
                                "slug": "private-picks",
                                "description": "",
                                "isPrivate": true,
                                "items": { "totalCount": 3 }
                              }
                            ]
                          }
                        }
                      }
                    }
                """.trimIndent()
            }
            respond(
                content = content,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val gql = GitHubGraphQlService(createClient(engine))
        val lists = gql.fetchViewerStarLists()

        assertEquals(listOf(null, "list_c1"), requestedCursors)
        assertEquals(2, lists.size)
        assertEquals("UL_1", lists[0].id)
        assertEquals("CLI Tools", lists[0].name)
        assertEquals("Favorite CLI tools", lists[0].description)
        assertEquals(false, lists[0].isPrivate)
        assertEquals(12, lists[0].itemCount)
        assertEquals("UL_2", lists[1].id)
        assertEquals(null, lists[1].description)
        assertEquals(true, lists[1].isPrivate)
        assertEquals(3, lists[1].itemCount)
    }

    @Test
    fun fetchStarListRepositoriesPaginatesAndDeduplicates() = runTest {
        val requestedCursors = mutableListOf<String?>()
        val engine = MockEngine { request ->
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            val vars = body["variables"]?.jsonObject
            assertEquals("UL_1", vars?.get("id")?.jsonPrimitive?.content)
            val after = vars?.get("after")?.jsonPrimitive?.content
            requestedCursors += after
            val content = if (after == null) {
                """
                    {
                      "data": {
                        "node": {
                          "items": {
                            "pageInfo": { "hasNextPage": true, "endCursor": "item_c1" },
                            "nodes": [
                              ${repoNodeJson("R_1", "octo/one")},
                              ${repoNodeJson("R_2", "octo/two")}
                            ]
                          }
                        }
                      }
                    }
                """.trimIndent()
            } else {
                """
                    {
                      "data": {
                        "node": {
                          "items": {
                            "pageInfo": { "hasNextPage": false, "endCursor": null },
                            "nodes": [
                              ${repoNodeJson("R_2", "octo/two")},
                              ${repoNodeJson("R_3", "octo/three")}
                            ]
                          }
                        }
                      }
                    }
                """.trimIndent()
            }
            respond(
                content = content,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val gql = GitHubGraphQlService(createClient(engine))
        val repos = gql.fetchStarListRepositories("UL_1")

        assertEquals(listOf(null, "item_c1"), requestedCursors)
        assertEquals(listOf("octo/one", "octo/two", "octo/three"), repos.map { it.fullName })
        assertTrue(repos.all { it.viewerHasStarred })
    }
}
