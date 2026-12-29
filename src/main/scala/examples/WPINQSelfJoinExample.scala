package examples

import java.sql.{Connection, DriverManager}

import chorus.rewriting.differential_privacy.{WPINQConfig, WPINQRewriter}
import chorus.schema.Schema
import chorus.sql.QueryParser

/** Shows why the WPINQ noise scale must account for self joins, using synthetic employees in an in-memory H2 database.
  *
  * An employee who has a manager and also manages others matches on both sides of the self join, so replacing this one row
  * changes the result twice. Each query runs on two tables of the same size that differ in one such row.
  *
  * The example prints the privacy loss between the two tables with noise of scale 1 / epsilon and with the scale chosen
  * by the rewriter. For independent Laplace noise, this loss is the total change of the counts divided
  * by the scale. A loss above epsilon exceeds the requested budget.
  */
object WPINQSelfJoinExample extends App {
  // Use the table schemas and metadata defined by the test classes
  System.setProperty("schema.config.path", "src/test/resources/schema.yaml")
  val database = Schema.getDatabase("test")

  // privacy budget
  val EPSILON = 1.0

  // A row (id, manager_id, department). The IDs 0 and 9 match no other row.
  type Row = (Int, Int, Int)
  val connection = DriverManager.getConnection("jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")

  def execute(sql: String): Unit = {
    val statement = connection.createStatement()
    try statement.execute(sql) finally statement.close()
  }

  def load(rows: Seq[Row]): Unit = {
    execute("DELETE FROM public.employees")
    execute("INSERT INTO public.employees VALUES " + rows.mkString(", "))
  }

  /** Runs the rewritten query and returns the weighted counts in the order of their bins. */
  def weightedCounts(query: String, rows: Seq[Row]): Seq[Double] = {
    load(rows)
    val isHistogram = query.contains("GROUP BY")
    // An infinite epsilon sets the noise scale to zero.
    val config = new WPINQConfig(Double.PositiveInfinity, database, fillMissingBins = isHistogram)
    val statement = connection.createStatement()
    val results = statement.executeQuery(new WPINQRewriter(config).run(query).toSql())
    val counts = Iterator.continually(results).takeWhile(_.next())
      .map { r => if (isHistogram) (r.getInt(1), r.getDouble(2)) else (0, r.getDouble(1)) }.toList
    statement.close()
    counts.sortBy(_._1).map(_._2)
  }

  def compare(query: String, before: Seq[Row], after: Seq[Row]): Unit = {
    val (x, y) = (weightedCounts(query, before), weightedCounts(query, after))
    val change = x.zip(y).map { case (a, b) => math.abs(a - b) }.sum
    val sensitivity = new WPINQRewriter(new WPINQConfig(EPSILON, database))
      .sensitivity(QueryParser.parseToRelTree(query, database))

    println(s"\n$query")
    println("  Weighted counts, first table:  " + x.map(v => f"$v%.3f").mkString(", "))
    println("  Weighted counts, second table: " + y.map(v => f"$v%.3f").mkString(", "))
    println(f"  Total change: $change%.3f")
    println(f"  Privacy loss at scale 1 / epsilon: ${change * EPSILON}%.3f")
    println(f"  Privacy loss at scale $sensitivity%.0f / epsilon: ${change * EPSILON / sensitivity}%.3f (chosen by the rewriter)")
  }

  execute("CREATE SCHEMA IF NOT EXISTS public")
  execute("CREATE TABLE public.employees(id INT, manager_id INT, department INT)")
  execute("CREATE TABLE public.departments(department_id INT)")
  execute("INSERT INTO public.departments VALUES (1), (2), (3), (4)")
  println(s"Requested epsilon: $EPSILON")

  val JOIN = "employees a JOIN employees b ON a.manager_id = b.id"

  // Employee 1 reports to 2 and manages 50 others, and replaces an employee who matches no one. The pair of 3 and 4 is
  // the same in both tables.
  val others = Seq((2, 0, 1), (3, 4, 1), (4, 0, 1)) ++ (101 to 150).map { id => (id, 1, 1) }
  compare(s"SELECT COUNT(*) FROM $JOIN", (9, 0, 1) +: others, (1, 2, 1) +: others)

  // Employee 1 of department 1 manages 50 employees of department 2 and is replaced by employee 3 of department 3, who
  // manages 50 employees of department 4. All four counts change.
  val teams = Seq((2, 0, 1), (4, 0, 3)) ++
    (101 to 150).map { id => (id, 1, 2) } ++ (201 to 250).map { id => (id, 3, 4) }
  compare(s"SELECT a.department, COUNT(*) FROM $JOIN GROUP BY a.department", (1, 2, 1) +: teams, (3, 4, 3) +: teams)

  connection.close()
}
