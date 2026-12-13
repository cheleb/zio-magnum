package com.augustnagro.magnum.ziomagnum

import zio.*
import zio.test.Assertion.*
import zio.test.{Spec as ZSpec, *}
import com.augustnagro.magnum.*
import java.sql.SQLException
import javax.sql.DataSource
import scala.util.control.NoStackTrace
import scala.language.implicitConversions
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.FiniteDuration

object TransactorSpec
    extends ZIOSpecDefault
    with RepositorySpec("sql/users.sql") {

  given SqlLogger =
    Slf4jMagnumLogger.logSlowQueries(1.micros)

  val userRepo = Repo[User, User, Int]

  private object BindingError
      extends RuntimeException("cannot bind")
      with NoStackTrace

  /** A value whose codec always throws when bound to a statement. */
  private case class Unbindable(value: String)
  private given DbCodec[Unbindable] =
    DbCodec[String].biMap(Unbindable(_), _ => throw BindingError)

  /** A value whose codec takes 500 ms to bind. */
  private case class SlowToBind(value: String)
  private given DbCodec[SlowToBind] =
    DbCodec[String].biMap(
      SlowToBind(_),
      v =>
        Thread.sleep(500)
        v.value
    )

  /** A value whose codec takes 500 ms to read. */
  private case class SlowToRead(value: String)
  private given DbCodec[SlowToRead] =
    DbCodec[String].biMap(
      s =>
        Thread.sleep(500)
        SlowToRead(s)
      ,
      _.value
    )

  /** Records the duration of each successful statement. */
  private class RecordingLogger extends SqlLogger:
    val durations = AtomicReference(Vector.empty[FiniteDuration])
    def log(event: SqlSuccessEvent): Unit =
      val _ = durations.updateAndGet(_ :+ event.execTime)
    def exceptionMsg(event: SqlExceptionEvent): String =
      event.cause.getMessage

  override def spec: ZSpec[TestEnvironment & Scope, Any] =
    suite("ZIO Magnum")(
      test("Transactor commits a transaction") {

        val program =
          for

            given DataSource <- ZIO.service[DataSource]
            _ <- transaction("test: commit")(
              sql"INSERT INTO users (name, myuuid) VALUES ('Test User', ${UUID.randomUUID()})".zUpdate
            )
            count <- sql"SELECT COUNT(*) FROM users".zQuery[Int]
          yield count

        program
          .map(count => assert(count(0))(equalTo(6)))

      },
      test("Transactor commits a transaction with repo") {
        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            _ <- transaction("test: commit")(
              userRepo.zInsert(
                User(0, "Test User", None, UUID.randomUUID(), None)
              )
            )
            count <- sql"SELECT COUNT(*) FROM users".zQuery[Int]
          yield count

        program
          .map(count => assert(count(0))(equalTo(6)))

      },
      test("Transactor rolls back a transaction") {
        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            _ <- ZIO.logDebug("Starting transaction")
            _ <- transaction("test: rollback")(
              sql"INSERT INTO users (name, myuuid) VALUES ('Test User', ${UUID.randomUUID()})".zUpdate
                *>
                  sql"SELECT booommmmm FROM users".zQuery[Int]
            ).ignore
            _ <- ZIO.logDebug("Transaction completed")
            count <- sql"SELECT COUNT(*) FROM users".zQuery[Int]
          yield count

        program
          .map(count => assert(count(0))(equalTo(5)))

      },
      test("Transactor rolls back a transaction with repo") {
        val program: RIO[DataSource, Vector[Int]] =
          for
            given DataSource <- ZIO.service[DataSource]
            _ <- transaction("test: rollback")(
              userRepo.zInsert(
                User(
                  0,
                  "Test User",
                  None,
                  UUID.randomUUID(),
                  Some(User.Id(UUID.randomUUID()))
                )
              )
                *>
                  sql"SELECT booommmmm FROM users"
                    .zQuery[Int]
            ).ignore
            count <- sql"SELECT COUNT(*) FROM users".zQuery[Int]
          yield count

        program
          .map(count => assert(count(0))(equalTo(5)))

      },
      test("Transactor rolls back a transaction if an IO fails outside JDBC") {
        val program: RIO[DataSource, Vector[Int]] =
          for
            given DataSource <- ZIO.service[DataSource]
            _ <- transaction("test: rollback")(
              userRepo.zInsert(
                User(
                  0,
                  "Test User",
                  None,
                  UUID.randomUUID(),
                  Some(User.Id(UUID.randomUUID()))
                )
              )
                *>
                  sql"SELECT count(*) FROM users"
                    .zQuery[Int]
                  *>
                  ZIO.die(new Exception("Boom") with NoStackTrace)
            ).sandbox.ignore
            count <- sql"SELECT COUNT(*) FROM users".zQuery[Int]
          yield count

        program
          .map(count => assert(count(0))(equalTo(5)))

      },
      test("zUpdate reports SQL errors as typed failures") {
        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            // name is NOT NULL: violates the constraint when executed
            exit <-
              sql"INSERT INTO users (name, myuuid) VALUES (NULL, ${UUID.randomUUID()})".zUpdate.exit
          yield exit

        program
          .map(exit => assert(exit)(fails(isSubtype[SQLException](anything))))

      },
      test("Parameter binding errors are typed failures") {
        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            value = Unbindable("boom")
            update <- sql"UPDATE users SET name = $value".zUpdate.exit
            query <- sql"SELECT id FROM users WHERE name = $value"
              .zQuery[Int]
              .exit
            stream <- sql"SELECT id FROM users WHERE name = $value"
              .zStream[Int]()
              .flatMap(_.runCollect)
              .exit
          yield (update, query, stream)

        program
          .map((update, query, stream) =>
            assert(update)(fails(equalTo(BindingError))) &&
              assert(query)(fails(equalTo(BindingError))) &&
              assert(stream)(fails(equalTo(BindingError)))
          )

      },
      test("Row decoding errors are typed failures") {
        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            // name is a text column holding non numeric values
            query <- sql"SELECT name FROM users".zQuery[Int].exit
            stream <- sql"SELECT name FROM users"
              .zStream[Int]()
              .flatMap(_.runCollect)
              .exit
          yield (query, stream)

        program
          .map((query, stream) =>
            assert(query)(fails(isSubtype[SQLException](anything))) &&
              // Magnum's ResultSetIterator wraps the driver exception
              assert(stream)(fails(isSubtype[SqlException](anything)))
          )

      },
      test("An invalid fetch size is a typed failure") {
        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            exit <- sql"SELECT id FROM users"
              .zStream[Int](fetchSize = -1)
              .flatMap(_.runCollect)
              .exit
          yield exit

        program
          .map(exit => assert(exit)(fails(isSubtype[SQLException](anything))))

      },
      test("zUpdate logs its duration in milliseconds") {
        val logger = RecordingLogger()

        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            _ <- {
              given SqlLogger = logger
              sql"UPDATE users SET name = name WHERE id = 1 AND pg_sleep(0.05) IS NOT NULL".zUpdate
            }
          yield logger.durations.get

        program
          .map(logged =>
            assertTrue(logged.size == 1, logged.head.toMillis >= 50)
          )

      },
      test("Logged durations exclude parameter binding") {
        val logger = RecordingLogger()

        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            value = SlowToBind("nobody")
            _ <- {
              given SqlLogger = logger
              sql"UPDATE users SET name = name WHERE name = $value".zUpdate *>
                sql"SELECT id FROM users WHERE name = $value".zQuery[Int]
            }
          yield logger.durations.get

        program
          .map(logged =>
            assertTrue(logged.size == 2, logged.forall(_.toMillis < 500))
          )

      },
      test("zQuery duration includes reading the rows") {
        val logger = RecordingLogger()

        val program =
          for
            given DataSource <- ZIO.service[DataSource]
            _ <- {
              given SqlLogger = logger
              sql"SELECT name FROM users WHERE id = 1".zQuery[SlowToRead]
            }
          yield logger.durations.get

        program
          .map(logged =>
            assertTrue(logged.size == 1, logged.head.toMillis >= 500)
          )

      }
    ).provide(
      Scope.default >>> testDataSouurceLayer
      // slf4jLogger
    ) @@ TestAspect.withLiveClock

}
